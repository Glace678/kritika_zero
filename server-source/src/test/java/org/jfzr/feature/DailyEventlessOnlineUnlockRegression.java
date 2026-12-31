// 【职责】验证无事件 DAY/WEEK 周期任务在线前置解锁与在线升级后直接 claim 领奖及负向守卫。
// 【上下游】在隔离 SQLite 与临时 DailyTodoInfo.xml 上直接驱动 DailyMissionRules 与 DailyMissionService。
// 【线程模型与不变量】固定注入时钟单线程顺序执行；不重登不二次预热，严守 ONCE、事件计数、等级、前置与防重不变量。
// 【修改后的验证入口】编译后运行 java org.jfzr.feature.DailyEventlessOnlineUnlockRegression 并联动日常回归。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class DailyEventlessOnlineUnlockRegression {
  private static final long OWNER = 61L;
  // 2026-12-24 06:00:00 Asia/Shanghai (Thursday)
  private static final Instant THU_AT_CUT = Instant.parse("2026-12-23T22:00:00Z");
  // 2026-12-25 06:00:00 Asia/Shanghai (Friday)
  private static final Instant FRI_AT_CUT = Instant.parse("2026-12-24T22:00:00Z");
  // 2026-12-31 06:00:00 Asia/Shanghai (Next Thursday)
  private static final Instant NEXT_THU_AT_CUT = Instant.parse("2026-12-30T22:00:00Z");

  private DailyEventlessOnlineUnlockRegression() {}

  public static void main(String[] args) throws Exception {
    verifyOnlinePrerequisiteUnlockDirectClaim();
    verifyOnlineLevelUpUnlockDirectClaimAndRollover();
    verifyNegativeGuardsRemainEnforced();
    System.out.println(
        "PASS DailyEventlessOnlineUnlockRegression: online prereq unlock, online level-up unlock,"
            + " rollover, negative guards");
  }

  private static void verifyOnlinePrerequisiteUnlockDirectClaim() throws Exception {
    Path home = Files.createTempDirectory("daily-eventless-prereq-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 30);
      var rules = writeFixture(home);
      var thu = new DailyMissionService(db, rules, Clock.fixed(THU_AT_CUT, ZoneOffset.UTC));

      thu.ensurePeriodicActive(OWNER);

      // Claim prerequisite Day_Level_Only without calling ensurePeriodicActive again.
      var prereq = thu.claim(OWNER, "Day_Level_Only");
      expect(prereq.granted() && prereq.gold() == 110, "Day_Level_Only claim failed");

      // Direct claim of newly unlocked eventless DAY rule succeeds and adds achievement points.
      var unlocked = thu.claim(OWNER, "Day_With_Prereq");
      expect(unlocked.granted() && unlocked.gold() == 125, "Day_With_Prereq direct claim failed");
      expect(
          thu.points(OWNER).equals(Map.of("DayPoint", 3, "WeekPoint", 3)),
          "points after direct prereq claim: " + thu.points(OWNER));

      // Duplicate claim within same period returns granted=false and does not double-grant.
      var dup = thu.claim(OWNER, "Day_With_Prereq");
      expect(!dup.granted(), "duplicate claim of Day_With_Prereq must return granted=false");
      expect(goldOf(db, OWNER) == 125, "duplicate claim must not change gold");
      expect(
          thu.points(OWNER).equals(Map.of("DayPoint", 3, "WeekPoint", 3)),
          "duplicate claim must not change points");
    } finally {
      removeDir(home);
    }
  }

  private static void verifyOnlineLevelUpUnlockDirectClaimAndRollover() throws Exception {
    Path home = Files.createTempDirectory("daily-eventless-lvlup-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 30);
      var rules = writeFixture(home);
      var thu = new DailyMissionService(db, rules, Clock.fixed(THU_AT_CUT, ZoneOffset.UTC));
      var fri = new DailyMissionService(db, rules, Clock.fixed(FRI_AT_CUT, ZoneOffset.UTC));
      var nextThu = new DailyMissionService(db, rules, Clock.fixed(NEXT_THU_AT_CUT, ZoneOffset.UTC));

      // Login warmup at lv30 does not activate lv50/lv60 rules.
      thu.ensurePeriodicActive(OWNER);

      // Online level-up to 50 without relogin or ensurePeriodicActive unlocks eventless DAY rule.
      setLevel(db, OWNER, 50);
      var day50 = thu.claim(OWNER, "Day_Eventless_Lv50");
      expect(day50.granted() && day50.gold() == 130, "Day_Eventless_Lv50 direct claim failed");
      expect(!thu.claim(OWNER, "Day_Eventless_Lv50").granted(), "same-day re-claim must be false");

      // Online level-up to 60 without relogin unlocks eventless WEEK rule.
      setLevel(db, OWNER, 60);
      var week60 = thu.claim(OWNER, "Week_Eventless_Lv60");
      expect(week60.granted() && week60.gold() == 180, "Week_Eventless_Lv60 direct claim failed");
      expect(
          !thu.claim(OWNER, "Week_Eventless_Lv60").granted(), "same-week re-claim must be false");
      expect(
          thu.points(OWNER).equals(Map.of("DayPoint", 5, "WeekPoint", 5)),
          "points after lv50/lv60 claims: " + thu.points(OWNER));

      // Cross-day rollover: DAY rule can be claimed again on Friday; WEEK rule cannot.
      expect(!fri.claim(OWNER, "Week_Eventless_Lv60").granted(), "same week blocked on Friday");
      var friDay = fri.claim(OWNER, "Day_Eventless_Lv50");
      expect(friDay.granted() && friDay.gold() == 210, "Friday Day_Eventless_Lv50 claim failed");

      // Cross-week rollover: WEEK rule can be claimed again next Thursday without warmup.
      var nextWeek = nextThu.claim(OWNER, "Week_Eventless_Lv60");
      expect(nextWeek.granted() && nextWeek.gold() == 260, "next week direct claim failed");
    } finally {
      removeDir(home);
    }
  }

  private static void verifyNegativeGuardsRemainEnforced() throws Exception {
    Path home = Files.createTempDirectory("daily-eventless-guards-");
    try (var db = new Database(home.resolve("fixture.db").toString(), soloOn())) {
      installSchema(db, 30);
      var rules = writeFixture(home);
      var thu = new DailyMissionService(db, rules, Clock.fixed(THU_AT_CUT, ZoneOffset.UTC));

      // Level below minLevel must fail.
      expectThrows(
          () -> thu.claim(OWNER, "Day_Eventless_Lv50"),
          IllegalArgumentException.class,
          "lv30 must not claim lv50 eventless DAY rule");
      expectThrows(
          () -> thu.claim(OWNER, "Week_Eventless_Lv60"),
          IllegalArgumentException.class,
          "lv30 must not claim lv60 eventless WEEK rule");

      // Completion level guard: minLevel=30 but completeLevel=40 must fail at lv30.
      expectThrows(
          () -> thu.claim(OWNER, "Day_Eventless_Complete40"),
          IllegalArgumentException.class,
          "lv30 must not claim completeLevel=40 eventless DAY rule");

      // Unmet prerequisite must fail.
      expectThrows(
          () -> thu.claim(OWNER, "Day_With_Prereq"),
          IllegalArgumentException.class,
          "unmet prerequisite must reject direct claim");

      // Weekday restriction mismatch (Friday-only on Thursday) must fail.
      expectThrows(
          () -> thu.claim(OWNER, "Day_Fri_Only"),
          IllegalArgumentException.class,
          "Friday-only rule must reject direct claim on Thursday");

      // Eventless ONCE rule without acceptOnce must still fail.
      expectThrows(
          () -> thu.claim(OWNER, "Once_Eventless"),
          IllegalArgumentException.class,
          "eventless ONCE rule must require acceptOnce before claim");

      // Event-based DAY/WEEK rules without completion must still fail.
      expectThrows(
          () -> thu.claim(OWNER, "Day_Stage_Clear"),
          IllegalArgumentException.class,
          "incomplete event-based DAY rule must reject claim");
      expectThrows(
          () -> thu.claim(OWNER, "Week_Stage_Clear"),
          IllegalArgumentException.class,
          "incomplete event-based WEEK rule must reject claim");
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
            <CompleteReward><Gold value="10"/><DailyTodoAchievementPoint value="1"/></CompleteReward>
          </item>
          <item><Id value="Day_With_Prereq"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><CompletedDailyTodo value="Day_Level_Only"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="15"/><DailyTodoAchievementPoint value="2"/></CompleteReward>
          </item>
          <item><Id value="Day_Eventless_Lv50"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="50"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(50,150)"/></CompleteCondition>
            <CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="2"/></CompleteReward>
          </item>
          <item><Id value="Week_Eventless_Lv60"/><MissionType value="GROUP"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="60"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(60,150)"/></CompleteCondition>
            <CompleteReward><Gold value="50"/><DailyTodoAchievementPoint value="3"/></CompleteReward>
          </item>
          <item><Id value="Day_Eventless_Complete40"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="30"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(40,150)"/></CompleteCondition>
            <CompleteReward><Gold value="20"/></CompleteReward>
          </item>
          <item><Id value="Day_Fri_Only"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/><DayOfWeeks><item value="FRIDAY"/></DayOfWeeks></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="20"/></CompleteReward>
          </item>
          <item><Id value="Once_Eventless"/><MissionType value="ONCE"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="40"/></CompleteReward>
          </item>
          <item><Id value="Day_Stage_Clear"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Shared"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="50"/></CompleteReward>
          </item>
          <item><Id value="Week_Stage_Clear"/><MissionType value="GROUP"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Shared"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="100"/></CompleteReward>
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
    try (var conn = db.open();
        var sql = conn.createStatement()) {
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

  private static long goldOf(Database db, long owner) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, owner);
      try (var rs = ps.executeQuery()) {
        expect(rs.next(), "character row missing");
        return rs.getLong(1);
      }
    }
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
