// 【职责】验证日常任务前置条件严格按前置规则自身周期键（DAY/WEEK/ONCE）校验并对缺失前置 fail-closed。
// 【上下游】在隔离 SQLite 与合成 DailyTodoInfo.xml 上直接驱动 DailyMissionRules 与 DailyMissionService。
// 【线程模型与不变量】固定注入时钟单线程顺序执行；历史周期前置回执不得跨周期放行，缺失前置不得抛异常或放行。
// 【修改后的验证入口】编译后运行 java org.jfzr.feature.DailyPrerequisitePeriodRegression。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class DailyPrerequisitePeriodRegression {
  private static final long OWNER = 93L;
  // 2026-12-24 06:00:00 Asia/Shanghai (Thursday)
  private static final Instant THU_AT_CUT = Instant.parse("2026-12-23T22:00:00Z");
  // 2026-12-25 06:00:00 Asia/Shanghai (Friday, same business week)
  private static final Instant FRI_AT_CUT = Instant.parse("2026-12-24T22:00:00Z");
  // 2026-12-31 06:00:00 Asia/Shanghai (Next Thursday, next business week)
  private static final Instant NEXT_THU_AT_CUT = Instant.parse("2026-12-30T22:00:00Z");

  private DailyPrerequisitePeriodRegression() {}

  public static void main(String[] args) throws Exception {
    verifyDayPrerequisiteIsolation();
    verifyWeekPrerequisiteIsolation();
    verifyOncePrerequisitePersistsAcrossRollover();
    verifyMissingPrerequisiteFailClosed();
    System.out.println(
        "PASS DailyPrerequisitePeriodRegression: DAY/WEEK/ONCE period isolation and missing-prereq"
            + " fail-closed");
  }

  private static void verifyDayPrerequisiteIsolation() throws Exception {
    Path home = Files.createTempDirectory("daily-prereq-day-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 60);
      var rules = writeFixture(home);
      var thu = service(db, rules, THU_AT_CUT);
      var fri = service(db, rules, FRI_AT_CUT);

      // Thursday: complete DAY prerequisite Prereq_Day -> unlocks Day_After_Day & Point_After_Day.
      completeDayPrereq(thu, "ev_thu_prereq_day");
      thu.ensurePeriodicActive(OWNER);
      expect(activeMissions(db, "2026-12-24").contains("Day_After_Day"), "thu Day_After_Day active");
      thu.record(OWNER, "ev_thu_after_day", DailyMissionRules.Event.STAGE_CLEAR, "Stage_After_Day");
      expect(thu.claim(OWNER, "Day_After_Day").granted(), "thu claim Day_After_Day");
      expect(thu.claim(OWNER, "Point_After_Day").granted(), "thu claim Point_After_Day");

      // Friday before re-doing Prereq_Day: all 4 entry points must reject Day_After_Day / Point_After_Day.
      fri.ensurePeriodicActive(OWNER);
      expect(!activeMissions(db, "2026-12-25").contains("Day_After_Day"), "fri Day_After_Day blocked");
      expectThrows(
          () -> fri.accept(OWNER, "Day_After_Day"),
          "Daily mission prerequisite is not complete",
          "fri accept Day_After_Day blocked");
      fri.record(OWNER, "ev_fri_blocked", DailyMissionRules.Event.STAGE_CLEAR, "Stage_After_Day");
      expect(!activeMissions(db, "2026-12-25").contains("Day_After_Day"), "fri record must not activate");
      expectThrows(
          () -> fri.claim(OWNER, "Day_After_Day"),
          "Daily mission is not claimable",
          "fri claim Day_After_Day blocked");

      // Earn enough DayPoint on Friday via Daily_Earn, still blocked on Point_After_Day.
      earnDailyPoints(fri, "ev_fri_earn");
      long goldBefore = readGold(db);
      expectThrows(
          () -> fri.claim(OWNER, "Point_After_Day"),
          "Daily mission is not available",
          "fri claim Point_After_Day blocked");
      expect(readGold(db) == goldBefore, "fri rejected Point_After_Day must not grant gold");

      // Friday after re-doing Prereq_Day: unlocks Day_After_Day & Point_After_Day.
      completeDayPrereq(fri, "ev_fri_prereq_day");
      fri.ensurePeriodicActive(OWNER);
      expect(activeMissions(db, "2026-12-25").contains("Day_After_Day"), "fri Day_After_Day unlocked");
      fri.record(OWNER, "ev_fri_after_day", DailyMissionRules.Event.STAGE_CLEAR, "Stage_After_Day");
      expect(fri.claim(OWNER, "Day_After_Day").granted(), "fri claim Day_After_Day unlocked");
      expect(fri.claim(OWNER, "Point_After_Day").granted(), "fri claim Point_After_Day unlocked");
    } finally {
      removeDir(home);
    }
  }

  private static void verifyWeekPrerequisiteIsolation() throws Exception {
    Path home = Files.createTempDirectory("daily-prereq-week-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 60);
      var rules = writeFixture(home);
      var thu = service(db, rules, THU_AT_CUT);
      var fri = service(db, rules, FRI_AT_CUT);
      var nextThu = service(db, rules, NEXT_THU_AT_CUT);

      // Thursday: complete WEEK prerequisite Prereq_Week.
      completeWeekPrereq(thu, "ev_thu_prereq_week");

      // Friday (same business week W:2026-12-24): WEEK prerequisite remains valid.
      fri.ensurePeriodicActive(OWNER);
      expect(activeMissions(db, "2026-12-25").contains("Day_After_Week"), "fri Day_After_Week valid");
      fri.record(OWNER, "ev_fri_after_week", DailyMissionRules.Event.STAGE_CLEAR, "Stage_After_Week");
      expect(fri.claim(OWNER, "Day_After_Week").granted(), "fri claim Day_After_Week");
      expect(fri.claim(OWNER, "Point_After_Week").granted(), "fri claim Point_After_Week");

      // Next Thursday (cross-week W:2026-12-31): WEEK prerequisite expired until re-completed.
      nextThu.ensurePeriodicActive(OWNER);
      expect(!activeMissions(db, "2026-12-31").contains("Day_After_Week"), "nextThu Day_After_Week blocked");
      expect(
          !activeMissions(db, "W:2026-12-31").contains("Week_After_Week"),
          "nextThu Week_After_Week blocked");
      expectThrows(
          () -> nextThu.accept(OWNER, "Day_After_Week"),
          "Daily mission prerequisite is not complete",
          "nextThu accept Day_After_Week blocked");
      nextThu.record(OWNER, "ev_next_blocked", DailyMissionRules.Event.STAGE_CLEAR, "Stage_After_Week");
      expect(!activeMissions(db, "2026-12-31").contains("Day_After_Week"), "nextThu record blocked");

      earnDailyPoints(nextThu, "ev_next_earn");
      expectThrows(
          () -> nextThu.claim(OWNER, "Point_After_Week"),
          "Daily mission is not available",
          "nextThu Point_After_Week blocked");

      // Re-complete Prereq_Week in the new business week -> unlocks all week-gated dependents.
      completeWeekPrereq(nextThu, "ev_next_prereq_week");
      nextThu.ensurePeriodicActive(OWNER);
      expect(activeMissions(db, "2026-12-31").contains("Day_After_Week"), "nextThu Day_After_Week unlocked");
      expect(
          activeMissions(db, "W:2026-12-31").contains("Week_After_Week"),
          "nextThu Week_After_Week unlocked");
      nextThu.record(OWNER, "ev_next_after_week", DailyMissionRules.Event.STAGE_CLEAR, "Stage_After_Week");
      expect(nextThu.claim(OWNER, "Day_After_Week").granted(), "nextThu claim Day_After_Week");
      expect(nextThu.claim(OWNER, "Week_After_Week").granted(), "nextThu claim Week_After_Week");
      expect(nextThu.claim(OWNER, "Point_After_Week").granted(), "nextThu claim Point_After_Week");
    } finally {
      removeDir(home);
    }
  }

  private static void verifyOncePrerequisitePersistsAcrossRollover() throws Exception {
    Path home = Files.createTempDirectory("daily-prereq-once-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 60);
      var rules = writeFixture(home);
      var thu = service(db, rules, THU_AT_CUT);
      var fri = service(db, rules, FRI_AT_CUT);
      var nextThu = service(db, rules, NEXT_THU_AT_CUT);

      // Before completing Prereq_Once: blocked on Thursday.
      thu.ensurePeriodicActive(OWNER);
      expect(!activeMissions(db, "2026-12-24").contains("Day_After_Once"), "thu Day_After_Once blocked");

      // Complete Prereq_Once once on Thursday.
      var accepted = thu.acceptOnce(OWNER, List.of("Prereq_Once"));
      expect(accepted.size() == 1, "acceptOnce Prereq_Once");
      thu.record(OWNER, "ev_once_1", DailyMissionRules.Event.ATTEMPT_ENHANCE, "*");
      expect(thu.claim(OWNER, "Prereq_Once").granted(), "claim Prereq_Once");

      // Friday (cross-day): remains valid without re-doing Prereq_Once.
      fri.ensurePeriodicActive(OWNER);
      expect(activeMissions(db, "2026-12-25").contains("Day_After_Once"), "fri Day_After_Once valid");
      fri.record(OWNER, "ev_fri_once_dep", DailyMissionRules.Event.STAGE_CLEAR, "Stage_After_Once");
      expect(fri.claim(OWNER, "Day_After_Once").granted(), "fri claim Day_After_Once");

      // Next Thursday (cross-week): still remains valid.
      nextThu.ensurePeriodicActive(OWNER);
      expect(activeMissions(db, "2026-12-31").contains("Day_After_Once"), "nextThu Day_After_Once valid");
      nextThu.record(OWNER, "ev_next_once_dep", DailyMissionRules.Event.STAGE_CLEAR, "Stage_After_Once");
      expect(nextThu.claim(OWNER, "Day_After_Once").granted(), "nextThu claim Day_After_Once");
    } finally {
      removeDir(home);
    }
  }

  private static void verifyMissingPrerequisiteFailClosed() throws Exception {
    Path home = Files.createTempDirectory("daily-prereq-missing-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 60);
      var rules = writeFixture(home);
      var thu = service(db, rules, THU_AT_CUT);

      // Must fail closed without NullPointerException across every entry point.
      thu.ensurePeriodicActive(OWNER);
      expect(
          !activeMissions(db, "2026-12-24").contains("Day_Missing_Prereq"),
          "Day_Missing_Prereq must not auto-activate");
      expectThrows(
          () -> thu.accept(OWNER, "Day_Missing_Prereq"),
          "Daily mission prerequisite is not complete",
          "accept Day_Missing_Prereq fail-closed");
      expect(
          thu.acceptOnce(OWNER, List.of("Once_Missing_Prereq")).isEmpty(),
          "acceptOnce Once_Missing_Prereq fail-closed");
      thu.record(OWNER, "ev_missing_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Missing");
      expect(
          !activeMissions(db, "2026-12-24").contains("Day_Missing_Prereq"),
          "record must not activate Day_Missing_Prereq");

      earnDailyPoints(thu, "ev_missing_earn");
      long goldBefore = readGold(db);
      expectThrows(
          () -> thu.claim(OWNER, "Point_Missing_Prereq"),
          "Daily mission is not available",
          "claim Point_Missing_Prereq fail-closed");
      expect(readGold(db) == goldBefore, "missing-prereq point claim must not grant gold");
    } finally {
      removeDir(home);
    }
  }

  private static void completeDayPrereq(DailyMissionService service, String eventId) throws Exception {
    service.record(OWNER, eventId, DailyMissionRules.Event.STAGE_CLEAR, "Stage_Prereq_Day");
    expect(service.claim(OWNER, "Prereq_Day").granted(), "claim Prereq_Day " + eventId);
  }

  private static void completeWeekPrereq(DailyMissionService service, String eventId) throws Exception {
    service.record(OWNER, eventId, DailyMissionRules.Event.STAGE_CLEAR, "Stage_Prereq_Week");
    expect(service.claim(OWNER, "Prereq_Week").granted(), "claim Prereq_Week " + eventId);
  }

  private static void earnDailyPoints(DailyMissionService service, String eventId) throws Exception {
    service.record(OWNER, eventId, DailyMissionRules.Event.STAGE_CLEAR, "Stage_Earn");
    expect(service.claim(OWNER, "Daily_Earn").granted(), "claim Daily_Earn " + eventId);
  }

  private static DailyMissionService service(Database db, DailyMissionRules rules, Instant instant) {
    return new DailyMissionService(db, rules, Clock.fixed(instant, ZoneOffset.UTC));
  }

  private static SoloBalance soloOn() {
    return new SoloBalance(true, 0, 0, 0, 1, 150, 0);
  }

  private static DailyMissionRules writeFixture(Path home) throws Exception {
    Path dir = home.resolve("Common/Database/DailyTodo");
    Files.createDirectories(dir);
    Files.writeString(
        dir.resolve("DailyTodoInfo.xml"),
        """
        <allm><DailyTodoInfo>
          <item><Id value="Daily_Earn"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Earn"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="10"/><DailyTodoAchievementPoint value="5"/></CompleteReward>
          </item>
          <item><Id value="Prereq_Day"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Prereq_Day"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="15"/><DailyTodoAchievementPoint value="5"/></CompleteReward>
          </item>
          <item><Id value="Day_After_Day"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Prereq_Day"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_After_Day"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="20"/></CompleteReward>
          </item>
          <item><Id value="Point_After_Day"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Prereq_Day"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DayPoint value="5"/></CompleteCondition>
            <CompleteReward><Gold value="25"/></CompleteReward>
          </item>
          <item><Id value="Prereq_Week"/><MissionType value="GROUP"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Prereq_Week"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="5"/></CompleteReward>
          </item>
          <item><Id value="Day_After_Week"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Prereq_Week"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_After_Week"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="35"/></CompleteReward>
          </item>
          <item><Id value="Week_After_Week"/><MissionType value="GROUP"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Prereq_Week"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_After_Week"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="40"/></CompleteReward>
          </item>
          <item><Id value="Point_After_Week"/><MissionType value="WEEKLY"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Prereq_Week"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><WeekPoint value="5"/></CompleteCondition>
            <CompleteReward><Gold value="45"/></CompleteReward>
          </item>
          <item><Id value="Prereq_Once"/><MissionType value="ONCE"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><AttemptEnhanceCount value="1"/></CompleteCondition>
            <CompleteReward><Gold value="50"/></CompleteReward>
          </item>
          <item><Id value="Day_After_Once"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Prereq_Once"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_After_Once"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="55"/></CompleteReward>
          </item>
          <item><Id value="Day_Missing_Prereq"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Missing_Prereq_Id"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Missing"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="60"/></CompleteReward>
          </item>
          <item><Id value="Once_Missing_Prereq"/><MissionType value="ONCE"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Missing_Prereq_Id"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="65"/></CompleteReward>
          </item>
          <item><Id value="Point_Missing_Prereq"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Missing_Prereq_Id"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DayPoint value="5"/></CompleteCondition>
            <CompleteReward><Gold value="70"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    return DailyMissionRules.load(home);
  }

  private static void installSchema(Database db, int level) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,gold INTEGER,delete_at TEXT)");
      sql.execute("INSERT INTO game_character VALUES(" + OWNER + "," + level + ",100,NULL)");
      Phase4FeatureSchema.apply(conn);
    }
  }

  private static Set<String> activeMissions(Database db, String period) throws Exception {
    var out = new TreeSet<String>();
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT mission FROM p4_daily_mission WHERE owner=? AND period=? AND claimed_at IS NULL")) {
      ps.setLong(1, OWNER);
      ps.setString(2, period);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    }
    return out;
  }

  private static long readGold(Database db) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery("SELECT gold FROM game_character WHERE id=" + OWNER)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void expectThrows(Action action, String expectedMessage, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      expect(
          expectedMessage.equals(ex.getMessage()),
          label + ": expected '" + expectedMessage + "', got '" + ex.getMessage() + "'");
      return;
    } catch (Throwable ex) {
      throw new AssertionError(label + ": expected IllegalArgumentException, got " + ex, ex);
    }
    throw new AssertionError(label + ": expected IllegalArgumentException but succeeded");
  }

  private static void expect(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Failed assertion: " + label);
    }
  }

  private static void removeDir(Path dir) throws Exception {
    try (var walk = Files.walk(dir)) {
      for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
