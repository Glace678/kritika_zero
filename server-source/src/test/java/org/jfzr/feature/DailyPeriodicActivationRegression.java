// 【职责】验证 DAY/WEEK 周期任务幂等预热、record 惰性激活、跨日跨周重置、resetDaily 重建与 eventId 去重。
// 【上下游】在隔离 SQLite 与临时 DailyTodoInfo.xml 上直接驱动 DailyMissionRules 与 DailyMissionService。
// 【线程模型与不变量】固定注入时钟单线程顺序执行；不手工 accept，不误激活 ONCE 或积分规则，重复事件不重复计数。
// 【修改后的验证入口】编译后运行 java org.jfzr.feature.DailyPeriodicActivationRegression 并联动日常全量回归。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class DailyPeriodicActivationRegression {
  private static final long OWNER = 51L;
  // 2026-12-24 06:00:00 Asia/Shanghai (Thursday)
  private static final Instant THU_AT_CUT = Instant.parse("2026-12-23T22:00:00Z");
  // 2026-12-25 06:00:00 Asia/Shanghai (Friday)
  private static final Instant FRI_AT_CUT = Instant.parse("2026-12-24T22:00:00Z");
  // 2026-12-31 06:00:00 Asia/Shanghai (Next Thursday)
  private static final Instant NEXT_THU_AT_CUT = Instant.parse("2026-12-30T22:00:00Z");

  private DailyPeriodicActivationRegression() {}

  public static void main(String[] args) throws Exception {
    verifyEnsurePeriodicActiveFilteringAndIdempotency();
    verifyLazyRecordActivationAndRollover();
    verifyResetDailyRewarmsPeriodicMissions();
    System.out.println(
        "PASS DailyPeriodicActivationRegression: ensurePeriodicActive, lazy record, rollover,"
            + " resetDaily, idempotency");
  }

  private static void verifyEnsurePeriodicActiveFilteringAndIdempotency() throws Exception {
    Path home = Files.createTempDirectory("daily-periodic-warmup-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 30);
      var rules = writeFixture(home);
      var thu = new DailyMissionService(db, rules, Clock.fixed(THU_AT_CUT, ZoneOffset.UTC));

      int first = thu.ensurePeriodicActive(OWNER);
      expect(first == 4, "expected 4 eligible periodic rules activated, got " + first);
      expect(
          activeMissions(db, OWNER).equals(
              Set.of("Day_Level_Only", "Day_Stage_Clear", "Day_Thu_Only", "Week_Stage_Clear")),
          "unexpected active missions: " + activeMissions(db, OWNER));
      expect(thu.ensurePeriodicActive(OWNER) == 0, "second ensurePeriodicActive must be idempotent");

      // Eventless DAY rule (level-only) should be claimable immediately after warmup.
      var levelClaim = thu.claim(OWNER, "Day_Level_Only");
      expect(levelClaim.granted() && levelClaim.gold() == 110, "eventless DAY rule claim failed");

      // Completing prerequisite Day_Level_Only unlocks Day_With_Prereq on next ensurePeriodicActive.
      int unlocked = thu.ensurePeriodicActive(OWNER);
      expect(unlocked == 1, "prerequisite-unlocked DAY rule should activate, got " + unlocked);
      expect(
          activeMissions(db, OWNER).contains("Day_With_Prereq"),
          "Day_With_Prereq missing after prerequisite completion");

      // Verify ONCE, DAY_POINT, WEEK_POINT, high-level, and Friday-only rules were NOT activated.
      Set<String> allRows = allMissions(db, OWNER);
      expect(!allRows.contains("Once_Stage_Clear"), "ONCE rule must not be auto-activated");
      expect(!allRows.contains("Day_Point_Rule"), "DAY_POINT rule must not be auto-activated");
      expect(!allRows.contains("Week_Point_Rule"), "WEEK_POINT rule must not be auto-activated");
      expect(!allRows.contains("Day_High_Level"), "high-level rule must not be activated at lv30");
      expect(!allRows.contains("Day_Fri_Only"), "Friday-only rule must not activate on Thursday");
    } finally {
      removeDir(home);
    }
  }

  private static void verifyLazyRecordActivationAndRollover() throws Exception {
    Path home = Files.createTempDirectory("daily-periodic-lazy-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 30);
      var rules = writeFixture(home);
      var thu = new DailyMissionService(db, rules, Clock.fixed(THU_AT_CUT, ZoneOffset.UTC));
      var fri = new DailyMissionService(db, rules, Clock.fixed(FRI_AT_CUT, ZoneOffset.UTC));
      var nextThu = new DailyMissionService(db, rules, Clock.fixed(NEXT_THU_AT_CUT, ZoneOffset.UTC));

      // No manual accept() or ensurePeriodicActive(): direct record(STAGE_CLEAR) lazily activates.
      thu.record(OWNER, "ev_thu_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Shared");
      // Duplicate eventId must be idempotent and must not double-count.
      thu.record(OWNER, "ev_thu_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Shared");

      expect(
          activeMissions(db, OWNER).equals(Set.of("Day_Stage_Clear", "Week_Stage_Clear")),
          "lazy record should activate matching DAY/WEEK only: " + activeMissions(db, OWNER));
      expect(
          !allMissions(db, OWNER).contains("Once_Stage_Clear"),
          "lazy record must not auto-activate ONCE rule");

      // Day_Stage_Clear needs 2 clears -> still not claimable after duplicate ev_thu_1.
      expectThrows(
          () -> thu.claim(OWNER, "Day_Stage_Clear"),
          IllegalArgumentException.class,
          "duplicate eventId must not complete 2-clear mission");

      // Second distinct event completes Day_Stage_Clear (2 clears) and Week_Stage_Clear (1 clear).
      thu.record(OWNER, "ev_thu_2", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Shared");
      var dayClaim = thu.claim(OWNER, "Day_Stage_Clear");
      expect(dayClaim.granted() && dayClaim.gold() == 150, "Day_Stage_Clear grant mismatch");
      var weekClaim = thu.claim(OWNER, "Week_Stage_Clear");
      expect(weekClaim.granted() && weekClaim.gold() == 250, "Week_Stage_Clear grant mismatch");
      expect(
          thu.points(OWNER).equals(Map.of("DayPoint", 5, "WeekPoint", 5)),
          "points after thu claims: " + thu.points(OWNER));

      // Online level-up to 60: Day_High_Level activates lazily on record without relogin.
      setLevel(db, OWNER, 60);
      thu.record(OWNER, "ev_thu_lv60", DailyMissionRules.Event.STAGE_CLEAR, "Stage_High");
      var highClaim = thu.claim(OWNER, "Day_High_Level");
      expect(highClaim.granted() && highClaim.gold() == 310, "online level-up lazy claim failed");

      // Cross-day rollover (Friday 06:00): old period cannot re-claim; new DAY period auto-activates.
      expect(!thu.claim(OWNER, "Day_Stage_Clear").granted(), "old day cannot be re-claimed");
      expect(!fri.claim(OWNER, "Week_Stage_Clear").granted(), "same week cannot be re-claimed on fri");
      expect(
          fri.points(OWNER).equals(Map.of("DayPoint", 0, "WeekPoint", 6)),
          "fri rollover points mismatch: " + fri.points(OWNER));

      fri.record(OWNER, "ev_fri_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Shared");
      fri.record(OWNER, "ev_fri_2", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Shared");
      var friDayClaim = fri.claim(OWNER, "Day_Stage_Clear");
      expect(friDayClaim.granted() && friDayClaim.gold() == 360, "fri Day_Stage_Clear grant");
      expect(
          fri.points(OWNER).equals(Map.of("DayPoint", 2, "WeekPoint", 7)),
          "fri points after claim: " + fri.points(OWNER));

      // Cross-week rollover (next Thursday 06:00): Week_Stage_Clear auto-activates again.
      nextThu.record(OWNER, "ev_next_thu_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Shared");
      var nextWeekClaim = nextThu.claim(OWNER, "Week_Stage_Clear");
      expect(nextWeekClaim.granted() && nextWeekClaim.gold() == 460, "next week claim failed");
      expect(
          nextThu.points(OWNER).equals(Map.of("DayPoint", 3, "WeekPoint", 3)),
          "next week points mismatch: " + nextThu.points(OWNER));
    } finally {
      removeDir(home);
    }
  }

  private static void verifyResetDailyRewarmsPeriodicMissions() throws Exception {
    Path home = Files.createTempDirectory("daily-periodic-reset-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 30);
      var rules = writeFixture(home);
      var thu = new DailyMissionService(db, rules, Clock.fixed(THU_AT_CUT, ZoneOffset.UTC));

      expect(thu.resetDaily(OWNER), "first resetDaily should succeed");
      expect(
          activeMissions(db, OWNER).equals(
              Set.of("Day_Level_Only", "Day_Stage_Clear", "Day_Thu_Only", "Week_Stage_Clear")),
          "resetDaily must re-warm eligible periodic missions: " + activeMissions(db, OWNER));
      expect(!thu.resetDaily(OWNER), "second resetDaily should be rejected by MaxUserResetCount");
    } finally {
      removeDir(home);
    }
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
          <item><Id value="Day_Level_Only"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="10"/></CompleteReward>
          </item>
          <item><Id value="Day_With_Prereq"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Day_Level_Only"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="15"/></CompleteReward>
          </item>
          <item><Id value="Day_Stage_Clear"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="2"/>
              <StageConditions><item><key value="Stage_Shared"/><value><ClearCount value="2"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="50"/><DailyTodoAchievementPoint value="2"/></CompleteReward>
          </item>
          <item><Id value="Day_High_Level"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="50"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_High"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="60"/><DailyTodoAchievementPoint value="1"/></CompleteReward>
          </item>
          <item><Id value="Day_Thu_Only"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><DayOfWeeks><item value="THURSDAY"/></DayOfWeeks></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="20"/></CompleteReward>
          </item>
          <item><Id value="Day_Fri_Only"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><DayOfWeeks><item value="FRIDAY"/></DayOfWeeks></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="20"/></CompleteReward>
          </item>
          <item><Id value="Week_Stage_Clear"/><MissionType value="GROUP"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Shared"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="100"/><DailyTodoAchievementPoint value="3"/></CompleteReward>
          </item>
          <item><Id value="Once_Stage_Clear"/><MissionType value="ONCE"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Shared"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="40"/></CompleteReward>
          </item>
          <item><Id value="Day_Point_Rule"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DayPoint value="2"/></CompleteCondition>
            <CompleteReward><Gold value="25"/></CompleteReward>
          </item>
          <item><Id value="Week_Point_Rule"/><MissionType value="WEEKLY"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><WeekPoint value="5"/></CompleteCondition>
            <CompleteReward><Gold value="35"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(
        dir.resolve("DailyTodoSupportInfo.xml"),
        "<allm><DailyTodoSupportInfo><MaxUserResetCount value=\"1\"/></DailyTodoSupportInfo></allm>");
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

  private static void setLevel(Database db, long owner, int level) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET level=? WHERE id=?")) {
      ps.setInt(1, level);
      ps.setLong(2, owner);
      ps.executeUpdate();
    }
  }

  private static Set<String> activeMissions(Database db, long owner) throws Exception {
    var out = new TreeSet<String>();
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT mission FROM p4_daily_mission WHERE owner=? AND claimed_at IS NULL")) {
      ps.setLong(1, owner);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    }
    return out;
  }

  private static Set<String> allMissions(Database db, long owner) throws Exception {
    var out = new TreeSet<String>();
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT mission FROM p4_daily_mission WHERE owner=?")) {
      ps.setLong(1, owner);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    }
    return out;
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void expectThrows(Action action, Class<? extends Throwable> expected, String label) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        return;
      }
      throw new AssertionError(label + ": expected " + expected.getSimpleName() + ", got " + ex, ex);
    }
    throw new AssertionError(label + ": expected " + expected.getSimpleName() + " but succeeded");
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
