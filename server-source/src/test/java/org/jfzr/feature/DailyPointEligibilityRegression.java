// 【职责】验证积分型日常任务领奖门禁（等级、星期、前置）与 rawPoints 周统计上界对称性。
// 【上游入口与下游输出】在隔离 SQLite 与合成 DailyTodo XML 上直接驱动 DailyMissionService 与 DailyGrants。
// 【线程模型与不变量】固定注入时钟单线程执行；不满足门禁时不得落回执或发奖，同周积分完整计入周窗口。
// 【修改后的验证入口】编译后运行 java org.jfzr.feature.DailyPointEligibilityRegression。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class DailyPointEligibilityRegression {
  private static final long OWNER = 88L;
  private static final Instant THU_MORNING = Instant.parse("2026-12-24T01:00:00Z"); // 2026-12-24 09:00 UTC+8
  private static final Instant FRI_MORNING = Instant.parse("2026-12-25T01:00:00Z"); // 2026-12-25 09:00 UTC+8
  private static final Instant NEXT_THU_MORNING = Instant.parse("2026-12-31T01:00:00Z"); // 2026-12-31 09:00 UTC+8

  private DailyPointEligibilityRegression() {}

  public static void main(String[] args) throws Exception {
    verifyPointRuleEligibilityGates();
    verifyRawPointsWeeklyUpperBound();
    System.out.println("PASS DailyPointEligibilityRegression: point-rule gates, idempotency, rawPoints week upper bound");
  }

  private static void verifyPointRuleEligibilityGates() throws Exception {
    Path home = Files.createTempDirectory("daily-point-eligibility-");
    try (var db = new Database(home.resolve("fixture.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      installSchema(db, 49);
      var rules = writeFixture(home);
      var thu = new DailyMissionService(db, rules, Clock.fixed(THU_MORNING, ZoneOffset.UTC));
      var fri = new DailyMissionService(db, rules, Clock.fixed(FRI_MORNING, ZoneOffset.UTC));

      // Earn 5 points on Thursday via Daily_Earn (minLevel=1) so both DayPoint(5) & WeekPoint(5) thresholds are met.
      expect(thu.accept(OWNER, "Daily_Earn"), "accept Daily_Earn");
      thu.record(OWNER, "ev_earn_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Earn");
      var earned = thu.claim(OWNER, "Daily_Earn");
      expect(earned.granted() && earned.gold() == 120, "Daily_Earn granted 20g + 5pts");

      // 1) Level below minLevel (49 < 50): rejected with no receipt and no gold.
      assertRejected(db, () -> thu.claim(OWNER, "Gated_Day_Point"), "Gated_Day_Point", 120, "day point minLevel");
      assertRejected(db, () -> thu.claim(OWNER, "Gated_Week_Point"), "Gated_Week_Point", 120, "week point minLevel");

      // 2) Level above maxLevel (151 > 150): rejected with no receipt and no gold.
      setLevel(db, 151);
      assertRejected(db, () -> thu.claim(OWNER, "Gated_Day_Point"), "Gated_Day_Point", 120, "day point maxLevel");
      assertRejected(db, () -> thu.claim(OWNER, "Gated_Week_Point"), "Gated_Week_Point", 120, "week point maxLevel");

      // 3) Valid level (60), wrong day-of-week (Friday vs Thursday): rejected with no receipt and no gold.
      setLevel(db, 60);
      assertRejected(db, () -> fri.claim(OWNER, "Gated_Week_Point"), "Gated_Week_Point", 120, "week point wrong day");

      // 4) Valid level (60) and Thursday, but prerequisite Prereq_Mission not completed: rejected.
      assertRejected(db, () -> thu.claim(OWNER, "Gated_Day_Point"), "Gated_Day_Point", 120, "day point prereq");
      assertRejected(db, () -> thu.claim(OWNER, "Gated_Week_Point"), "Gated_Week_Point", 120, "week point prereq");

      // 5) Complete prerequisite Prereq_Mission -> now all gates satisfied.
      expect(thu.accept(OWNER, "Prereq_Mission"), "accept Prereq_Mission");
      thu.record(OWNER, "ev_prereq_1", DailyMissionRules.Event.ATTEMPT_ENHANCE, "*");
      var prereq = thu.claim(OWNER, "Prereq_Mission");
      expect(prereq.granted() && prereq.gold() == 130, "Prereq_Mission granted 10g");

      // Still rejected on Friday for Thursday-only Gated_Week_Point even after prerequisite is done.
      assertRejected(db, () -> fri.claim(OWNER, "Gated_Week_Point"), "Gated_Week_Point", 130, "day-of-week after prereq");

      // Succeeds on Thursday and is idempotent on repeat claim.
      var dayClaim = thu.claim(OWNER, "Gated_Day_Point");
      expect(dayClaim.granted() && dayClaim.gold() == 170, "Gated_Day_Point granted 40g");
      var dayRepeat = thu.claim(OWNER, "Gated_Day_Point");
      expect(!dayRepeat.granted() && readGold(db) == 170, "Gated_Day_Point repeat idempotent");

      var weekClaim = thu.claim(OWNER, "Gated_Week_Point");
      expect(weekClaim.granted() && weekClaim.gold() == 250, "Gated_Week_Point granted 80g");
      var weekRepeat = thu.claim(OWNER, "Gated_Week_Point");
      expect(!weekRepeat.granted() && readGold(db) == 250, "Gated_Week_Point repeat idempotent");
    } finally {
      removeDir(home);
    }
  }

  private static void verifyRawPointsWeeklyUpperBound() throws Exception {
    Path home = Files.createTempDirectory("daily-rawpoints-week-");
    try (var db = new Database(home.resolve("fixture.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      installSchema(db, 60);
      var rules = writeFixture(home);
      var thu = new DailyMissionService(db, rules, Clock.fixed(THU_MORNING, ZoneOffset.UTC));
      var fri = new DailyMissionService(db, rules, Clock.fixed(FRI_MORNING, ZoneOffset.UTC));
      var nextThu = new DailyMissionService(db, rules, Clock.fixed(NEXT_THU_MORNING, ZoneOffset.UTC));

      // Thursday: +5 pts
      expect(thu.accept(OWNER, "Daily_Earn"), "thu accept Daily_Earn");
      thu.record(OWNER, "ev_w_thu", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Earn");
      expect(thu.claim(OWNER, "Daily_Earn").granted(), "thu claim Daily_Earn");

      // Friday (same business week): +5 pts
      expect(fri.accept(OWNER, "Daily_Earn"), "fri accept Daily_Earn");
      fri.record(OWNER, "ev_w_fri", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Earn");
      expect(fri.claim(OWNER, "Daily_Earn").granted(), "fri claim Daily_Earn");

      // Next Thursday (next business week): +5 pts, must NOT leak into previous week
      expect(nextThu.accept(OWNER, "Daily_Earn"), "nextThu accept Daily_Earn");
      nextThu.record(OWNER, "ev_w_next", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Earn");
      expect(nextThu.claim(OWNER, "Daily_Earn").granted(), "nextThu claim Daily_Earn");

      LocalDate thuDay = LocalDate.of(2026, 12, 24);
      try (var conn = db.open()) {
        int[] pts = DailyGrants.rawPoints(conn, OWNER, thuDay);
        expect(pts[0] == 5, "rawPoints(thu) dayPoint should include only Thursday (got " + pts[0] + ")");
        expect(pts[1] == 10, "rawPoints(thu) weekPoint should include full week Thu+Fri=10 (got " + pts[1] + ")");
      }
    } finally {
      removeDir(home);
    }
  }

  private static void assertRejected(
      Database db, Action action, String missionId, long expectedGold, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError(label + ": expected IllegalArgumentException but succeeded");
    } catch (IllegalArgumentException ex) {
      expect("Daily mission is not available".equals(ex.getMessage()),
          label + ": unexpected message: " + ex.getMessage());
    }
    expect(readGold(db) == expectedGold, label + ": gold must remain unchanged");
    expect(receiptCount(db, missionId) == 0, label + ": no receipt may be written");
  }

  private static DailyMissionRules writeFixture(Path home) throws Exception {
    Path dir = home.resolve("Common/Database/DailyTodo");
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("DailyTodoInfo.xml"), """
        <allm><DailyTodoInfo>
          <item><Id value="Daily_Earn"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Earn"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="20"/><DailyTodoAchievementPoint value="5"/></CompleteReward>
          </item>
          <item><Id value="Prereq_Mission"/><MissionType value="ONCE"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><AttemptEnhanceCount value="1"/></CompleteCondition>
            <CompleteReward><Gold value="10"/></CompleteReward>
          </item>
          <item><Id value="Gated_Day_Point"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="50"/>
              <DayOfWeeks><item value="Thursday"/></DayOfWeeks>
              <CompletedDailyTodo value="Prereq_Mission"/>
            </AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DayPoint value="5"/></CompleteCondition>
            <CompleteReward><Gold value="40"/></CompleteReward>
          </item>
          <item><Id value="Gated_Week_Point"/><MissionType value="WEEKLY"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="50"/>
              <DayOfWeeks><item value="Thursday"/></DayOfWeeks>
              <CompletedDailyTodo value="Prereq_Mission"/>
            </AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><WeekPoint value="5"/></CompleteCondition>
            <CompleteReward><Gold value="80"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    return DailyMissionRules.load(home);
  }

  private static void installSchema(Database db, int level) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,gold INTEGER,delete_at TEXT)");
      sql.execute("INSERT INTO game_character VALUES(" + OWNER + "," + level + ",100,NULL)");
      Phase4FeatureSchema.apply(conn);
    }
  }

  private static void setLevel(Database db, int level) throws Exception {
    try (var conn = db.open(); var st = conn.prepareStatement("UPDATE game_character SET level=? WHERE id=?")) {
      st.setInt(1, level);
      st.setLong(2, OWNER);
      st.executeUpdate();
    }
  }

  private static long readGold(Database db) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement();
        var rs = st.executeQuery("SELECT gold FROM game_character WHERE id=" + OWNER)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static int receiptCount(Database db, String missionId) throws Exception {
    try (var conn = db.open();
        var st = conn.prepareStatement("SELECT count(*) FROM p4_daily_mission WHERE owner=? AND mission=?")) {
      st.setLong(1, OWNER);
      st.setString(2, missionId);
      try (var rs = st.executeQuery()) {
        rs.next();
        return rs.getInt(1);
      }
    }
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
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
