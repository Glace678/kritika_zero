// 【模块职责】验证 WEEKLY 任务在事务校验与可用性索引层均复用 DailyGrants.businessWeek 周四周期键。
// 【上游入口与下游输出】创建隔离 SQLite 合成库，直接调用 QuestEligibilityRules、QuestAvailabilityIndex 与 QuestRuntimeDao。
// 【线程模型与不变量】单线程隔离库运行，不接触真实存档；核对周四/周一/次周四周期键、拒绝码与非周常类型不变性。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动任务周期键或索引资格规则后重跑本回归及 QuestClearAllSectorAndRepeatLimitRegression。
package org.jfzr.data.dao;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;

public final class QuestWeeklyBusinessWeekRegression {
  private static final long OWNER = 201L;
  private static final LocalDate THU_WEEK1 = LocalDate.of(2026, 12, 24);
  private static final LocalDate MON_WEEK1 = LocalDate.of(2026, 12, 28);
  private static final LocalDate WED_WEEK1 = LocalDate.of(2026, 12, 30);
  private static final LocalDate THU_WEEK2 = LocalDate.of(2026, 12, 31);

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
      verifyWeeklyCycleConsistencyAndReset(db);
      verifyLiveRuntimeWeeklyFlow(db);
      verifyOtherCategoriesUnchanged(db);
    }
    System.out.println("PASS QuestWeeklyBusinessWeekRegression");
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/progression_defaults.sql")) {
        runSqlResource(sql, resource);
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
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
          + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
          + "EquipInfo_MaxDurability REAL,EquipInfo_EquipCategory TEXT)");
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER,scope TEXT)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,"
          + "CashInventoryNumber INTEGER,src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
          + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
          + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
          + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
          + "tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(20,1000,'test'),(21,2000,'test')");
      sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level','75','test')");
      seedActorsAndRules(conn, sql);
    }
  }

  private static void runSqlResource(Statement sql, String resource) throws Exception {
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

  private static void seedActorsAndRules(Connection conn, Statement sql) throws Exception {
    sql.execute("INSERT INTO ClassInfo VALUES('1','WARRIOR','SWORD')");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'weekly-test','fixture')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
        + " VALUES(" + OWNER + ",1,0,'WeeklyHero',20,1,0)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(" + OWNER + ",0)");
    sql.execute("INSERT INTO quest_category_zh VALUES('MAIN','主线'),('DAILY','日常'),"
        + "('LIMIT_DAILY','限时日常'),('WEEKLY','周常'),('REPEAT','重复')");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('quest.max_accepted','20','test'),"
        + "('quest.batch_main_level_gap','1','test')");
    sql.execute("INSERT OR REPLACE INTO quest_reward_by_level VALUES(10,0,0,'test')");
    String emptyBody = "<Quest><AcceptCondition/><CompleteCondition/></Quest>";
    insertRule(conn, "Q_WEEKLY", "WEEKLY", emptyBody);
    insertRule(conn, "Q_WEEKLY_LIVE", "WEEKLY", emptyBody);
    insertRule(conn, "Q_DAILY", "DAILY", emptyBody);
    insertRule(conn, "Q_LIMIT_DAILY", "LIMIT_DAILY", emptyBody);
    insertRule(conn, "Q_REPEAT", "REPEAT",
        "<Quest><AcceptCondition><RepeatCount value=\"2\"/></AcceptCondition><CompleteCondition/></Quest>");
    insertRule(conn, "Q_MAIN_ONCE", "MAIN", emptyBody);
  }

  private static void insertRule(Connection conn, String id, String category, String xml) throws Exception {
    String header = "<Quest><Id value=\"" + id + "\"/><Category value=\"" + category + "\"/><Level value=\"10\"/>";
    String fullXml = header + xml.substring("<Quest>".length());
    try (var rule = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,10,?,'test')");
        var listed = conn.prepareStatement("INSERT INTO Quest(Id) VALUES(?)")) {
      rule.setString(1, id);
      rule.setString(2, category);
      rule.setString(3, fullXml);
      rule.executeUpdate();
      listed.setString(1, id);
      listed.executeUpdate();
    }
  }

  private static void verifyWeeklyCycleConsistencyAndReset(Database db) throws Exception {
    var rules = new QuestRulesDao(db);
    var weekly = rules.find("Q_WEEKLY");
    var acceptRule = QuestAvailabilityIndex.AcceptRule.from(
        weekly.id(), weekly.category(), weekly.accept());
    try (var conn = db.open()) {
      String thuCycle = QuestEligibilityRules.cycle(conn, OWNER, weekly, THU_WEEK1);
      String monCycle = QuestEligibilityRules.cycle(conn, OWNER, weekly, MON_WEEK1);
      String wedCycle = QuestEligibilityRules.cycle(conn, OWNER, weekly, WED_WEEK1);
      String nextThuCycle = QuestEligibilityRules.cycle(conn, OWNER, weekly, THU_WEEK2);
      check("2026-12-24".equals(thuCycle), "expected 2026-12-24 on Thursday, got " + thuCycle);
      check(thuCycle.equals(monCycle), "Monday must share Thursday cycle key: " + monCycle);
      check(thuCycle.equals(wedCycle), "Wednesday must share Thursday cycle key: " + wedCycle);
      check("2026-12-31".equals(nextThuCycle), "expected 2026-12-31 on next Thursday, got " + nextThuCycle);
      check(DailyGrants.businessWeek(DailyGrants.businessDay()).toString()
              .equals(QuestEligibilityRules.cycle(conn, OWNER, weekly)),
          "default cycle must match DailyGrants.businessWeek(DailyGrants.businessDay())");

      checkWeeklyEligible(conn, weekly, acceptRule, THU_WEEK1, thuCycle, true);
      recordCompletion(conn, "Q_WEEKLY", thuCycle);
      checkWeeklyEligible(conn, weekly, acceptRule, THU_WEEK1, thuCycle, false);
      checkWeeklyEligible(conn, weekly, acceptRule, MON_WEEK1, monCycle, false);
      checkWeeklyEligible(conn, weekly, acceptRule, WED_WEEK1, wedCycle, false);

      checkWeeklyEligible(conn, weekly, acceptRule, THU_WEEK2, nextThuCycle, true);
      recordCompletion(conn, "Q_WEEKLY", nextThuCycle);
      checkWeeklyEligible(conn, weekly, acceptRule, THU_WEEK2, nextThuCycle, false);
    }
  }

  private static void checkWeeklyEligible(
      Connection conn,
      QuestRulesDao.Rule rule,
      QuestAvailabilityIndex.AcceptRule acceptRule,
      LocalDate day,
      String cycle,
      boolean expected) throws Exception {
    String acceptFail = QuestEligibilityRules.eligibilityFailure(conn, OWNER, rule, false, day);
    String completeFail = QuestEligibilityRules.completionHistoryFailure(conn, OWNER, rule, cycle);
    boolean indexed = new QuestAvailabilityIndex.AvailabilityState(conn, OWNER, day).eligible(acceptRule);
    if (expected) {
      check(acceptFail.isEmpty(), "expected accept eligible on " + day + ", got " + acceptFail);
      check(completeFail.isEmpty(), "expected complete eligible on " + day + ", got " + completeFail);
      check(indexed, "expected AvailabilityState eligible on " + day);
    } else {
      check("QUEST_CYCLE_COMPLETED".equals(acceptFail),
          "expected QUEST_CYCLE_COMPLETED on accept for " + day + ", got " + acceptFail);
      check("QUEST_CYCLE_COMPLETED".equals(completeFail),
          "expected QUEST_CYCLE_COMPLETED on complete for " + day + ", got " + completeFail);
      check(!indexed, "expected AvailabilityState to reject completed weekly quest on " + day);
    }
  }

  private static void verifyLiveRuntimeWeeklyFlow(Database db) throws Exception {
    var plain = new QuestRuntimeDao(db, false);
    var indexed = new QuestRuntimeDao(db, true);
    String expectedCycle = DailyGrants.businessWeek(DailyGrants.businessDay()).toString();
    check(indexed.registerStageAvailable(OWNER, List.of("Q_WEEKLY_LIVE"), false) == 1,
        "initial indexed registration for Q_WEEKLY_LIVE failed");
    check(plain.accept(OWNER, "Q_WEEKLY_LIVE").ok(), "initial accept for Q_WEEKLY_LIVE failed");
    check(plain.complete(OWNER, "Q_WEEKLY_LIVE", "", false).ok(), "initial complete for Q_WEEKLY_LIVE failed");
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT cycle FROM character_quest_reward_event WHERE character_id=? AND quest_id='Q_WEEKLY_LIVE'")) {
      ps.setLong(1, OWNER);
      try (var rs = ps.executeQuery()) {
        check(rs.next() && expectedCycle.equals(rs.getString(1)),
            "persisted WEEKLY cycle must match DailyGrants.businessWeek: " + expectedCycle);
      }
    }
    var reaccept = plain.accept(OWNER, "Q_WEEKLY_LIVE");
    check(!reaccept.ok() && "QUEST_CYCLE_COMPLETED".equals(reaccept.code()),
        "duplicate accept in same week must fail with QUEST_CYCLE_COMPLETED, got " + reaccept.code());
    check(plain.registerAvailable(OWNER, List.of("Q_WEEKLY_LIVE")) == 0,
        "plain registerAvailable must exclude completed WEEKLY quest");
    check(indexed.registerStageAvailable(OWNER, List.of("Q_WEEKLY_LIVE"), false) == 0,
        "indexed registerStageAvailable must exclude completed WEEKLY quest");
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "INSERT INTO character_quest(character_id,quest_id,state,source,on_notice,quest_type)"
                + " VALUES(?,'Q_WEEKLY_LIVE','COMPLETABLE','test',0,'周常')")) {
      ps.setLong(1, OWNER);
      ps.executeUpdate();
    }
    var recompute = plain.complete(OWNER, "Q_WEEKLY_LIVE", "", false);
    check(!recompute.ok() && "QUEST_CYCLE_COMPLETED".equals(recompute.code()),
        "stale complete in same week must fail with QUEST_CYCLE_COMPLETED, got " + recompute.code());
  }

  private static void verifyOtherCategoriesUnchanged(Database db) throws Exception {
    var rules = new QuestRulesDao(db);
    var daily = rules.find("Q_DAILY");
    var limitDaily = rules.find("Q_LIMIT_DAILY");
    var repeat = rules.find("Q_REPEAT");
    var mainOnce = rules.find("Q_MAIN_ONCE");
    try (var conn = db.open()) {
      check("2026-12-24".equals(QuestEligibilityRules.cycle(conn, OWNER, daily, THU_WEEK1)),
          "DAILY cycle changed");
      check("2026-12-28".equals(QuestEligibilityRules.cycle(conn, OWNER, daily, MON_WEEK1)),
          "DAILY cycle must advance by day");
      check("2026-12-24".equals(QuestEligibilityRules.cycle(conn, OWNER, limitDaily, THU_WEEK1)),
          "LIMIT_DAILY cycle changed");
      check("0".equals(QuestEligibilityRules.cycle(conn, OWNER, repeat, THU_WEEK1)),
          "REPEAT cycle before completion must be 0");
      recordCompletion(conn, "Q_REPEAT", "0");
      check("1".equals(QuestEligibilityRules.cycle(conn, OWNER, repeat, THU_WEEK1)),
          "REPEAT cycle after first completion must be 1");
      check("once".equals(QuestEligibilityRules.cycle(conn, OWNER, mainOnce, THU_WEEK1)),
          "MAIN one-time cycle must be once");
      recordCompletion(conn, "Q_MAIN_ONCE", "once");
      var mainAccept = QuestAvailabilityIndex.AcceptRule.from(
          mainOnce.id(), mainOnce.category(), mainOnce.accept());
      check("QUEST_ALREADY_COMPLETED".equals(
          QuestEligibilityRules.eligibilityFailure(conn, OWNER, mainOnce, false, THU_WEEK2)),
          "MAIN one-time quest must remain blocked next week");
      check(!new QuestAvailabilityIndex.AvailabilityState(conn, OWNER, THU_WEEK2).eligible(mainAccept),
          "MAIN one-time quest must remain unavailable in index next week");
    }
  }

  private static void recordCompletion(Connection conn, String questId, String cycle) throws Exception {
    try (var hist = conn.prepareStatement(
            "INSERT OR IGNORE INTO character_quest_history(character_id,quest_id,quest_type)"
                + " VALUES(?,?,'周常')");
        var ev = conn.prepareStatement(
            "INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item)"
                + " VALUES(?,?,'COMPLETE',?,'')")) {
      hist.setLong(1, OWNER);
      hist.setString(2, questId);
      hist.executeUpdate();
      ev.setLong(1, OWNER);
      ev.setString(2, questId);
      ev.setString(3, cycle);
      ev.executeUpdate();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
