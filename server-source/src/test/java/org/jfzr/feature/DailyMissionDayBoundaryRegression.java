/* 【模块职责】验证北京时间六点跨日的日常接取、领奖时间与周积分来自同一业务时刻。
 * 【上游入口与下游输出】走正式日常服务及 Phase4 原始建表，用原规则验证重复请求、独立日规则验证时钟。
 * 【线程模型与不变量】测试时钟在第一次读取后跨过日切；同一事务不能混用两个日期。
 * 【安全修改指南】保留逐项落库、重复领奖与星期四换周检查，不以客户端回执代替数据库。 */
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class DailyMissionDayBoundaryRegression {
  private static final long OWNER = 17;
  private static final Instant BEFORE = Instant.parse("2026-12-23T21:59:59Z");
  private static final Instant AFTER = Instant.parse("2026-12-23T22:00:01Z");
  private DailyMissionDayBoundaryRegression() {}

  private static final class CrossCutoff extends Clock {
    private boolean read;
    public ZoneId getZone() { return ZoneOffset.UTC; }
    public Clock withZone(ZoneId zone) { return this; }
    public Instant instant() {
      var answer = read ? AFTER : BEFORE;
      read = true;
      return answer;
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && args[0].equals("--timer-only")) {
      verifyTimer();
      return;
    }
    verify(DailyMissionRules.load(Path.of(args[0])));
  }

  public static void verify(DailyMissionRules original) throws Exception {
    verifyTimer();
    Path home = Files.createTempDirectory("phase22-daily-clock-");
    try (var db = new Database(home.resolve("fixture.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      install(db);
      var failures = new ArrayList<String>();
      var nativeRule = original.rules().get("DailyTodo_Once_001");
      if (nativeRule == null || nativeRule.period() != DailyMissionRules.Period.ONCE) {
        throw new AssertionError("required original once rule is absent");
      }
      var service = new DailyMissionService(db, original, new CrossCutoff());
      var states = service.acceptOnce(OWNER, List.of(nativeRule.id(), nativeRule.id(), nativeRule.id()));
      expect(states.size() == 1 && states.getFirst().completable(), failures,
          "native once request returned duplicates");
      expect(stamp(db, nativeRule.id(), "accepted_at") == BEFORE.getEpochSecond(), failures,
          "native acceptance time");
      var authored = authoredRules(home);
      verifyDaily(db, authored, failures);
      verifyAlternatives(db, authored, failures);
      if (!failures.isEmpty()) {
        throw new AssertionError(String.join("; ", failures));
      }
      System.out.println("native DailyTodo_Once_001 and actual DDL passed;"
          + " owned 06:00 Thursday day/week cutoff passed");
    } finally {
      removeFixture(home);
    }
  }

  private static void verifyTimer() {
    var stamps = List.of(
        "2026-12-24T05:59:57.000000001+08:00",
        "2026-12-24T05:59:58.100000000+08:00",
        "2026-12-24T05:59:58+08:00",
        "2026-12-24T05:59:59.999999999+08:00",
        "2026-12-24T06:00+08:00",
        "2026-12-24T06:00:00.100000000+08:00",
        "2026-12-24T18:30:15.500000000+08:00");
    long[] expected = {3, 2, 2, 1, 86400, 86400, 41385};
    var actual = new ArrayList<Long>();
    var failures = new ArrayList<String>();
    for (int index = 0; index < stamps.size(); index++) {
      var stamp = ZonedDateTime.parse(stamps.get(index));
      long delay = DailyTimer.delayToNextCut(stamp);
      actual.add(delay);
      var next = stamp.plusSeconds(delay);
      expect(delay == expected[index], failures, stamps.get(index));
      var elapsed = Duration.between(stamp, next);
      expect(elapsed.getSeconds() == delay, failures, "positive timer delay");
      var cut = stamp.toLocalDate().atTime(6, 0).atZone(stamp.getZone());
      if (!cut.isAfter(stamp)) {
        cut = cut.plusDays(1);
      }
      expect(!next.isBefore(cut) && next.minusSeconds(1).isBefore(cut), failures,
          "timer must fire on/after the first cutoff, never a second late");
    }
    if (!failures.isEmpty()) {
      throw new AssertionError("daily timer fires before business cutoff: " + actual + " " + failures);
    }
    System.out.println("PASS daily timer exact seven second-ceiling choices " + actual);
  }

  private static void removeFixture(Path home) throws Exception {
    try (var paths = Files.walk(home)) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  private static void install(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,gold INTEGER,delete_at TEXT)");
      sql.execute("INSERT INTO game_character VALUES(17,90,100,NULL)");
      Phase4FeatureSchema.apply(conn);
    }
  }

  private static DailyMissionRules authoredRules(Path home) throws Exception {
    Path folder = home.resolve("Common/Database/DailyTodo");
    Files.createDirectories(folder);
    String rule = """
        <allm><DailyTodoInfo><item><Id value="Cutoff_Day"/><MissionType value="REPEAT"/>
        <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
        <ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><Level value="(1,150)"/>
        </CompleteCondition><CompleteReward><Gold value="11"/><DailyTodoAchievementPoint value="2"/>
        </CompleteReward></item></DailyTodoInfo></allm>
        """;
    String alternative = """
        <item><Id value="Either_Route"/><MissionType value="ONCE"/>
        <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
        <ExcludeCondition><Enable value="false"/></ExcludeCondition>
        <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="2"/>
        <StageConditions><item><key value="Route_A"/><value><ClearCount value="2"/></value></item>
        <item><key value="Route_B"/><value><ClearCount value="2"/></value></item></StageConditions>
        </CompleteCondition><CompleteReward><Gold value="3"/></CompleteReward></item>
        """;
    Files.writeString(folder.resolve("DailyTodoInfo.xml"), rule.replace("</DailyTodoInfo>",
        alternative + "</DailyTodoInfo>"));
    Files.writeString(folder.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    return DailyMissionRules.load(home);
  }

  private static void verifyDaily(Database db, DailyMissionRules rules, List<String> failures) throws Exception {
    String id = "Cutoff_Day";
    var accept = new DailyMissionService(db, rules, new CrossCutoff());
    expect(accept.accept(OWNER, id), failures, "day row acceptance");
    expect(stamp(db, id, "accepted_at") == BEFORE.getEpochSecond(), failures, "day acceptance crossed period");
    var claim = new DailyMissionService(db, rules, new CrossCutoff()).claim(OWNER, id);
    expect(claim.granted() && claim.gold() == 111, failures, "one eleven-gold grant");
    expect(stamp(db, id, "claimed_at") == BEFORE.getEpochSecond(), failures, "claim crossed period");
    var prior = new DailyMissionService(db, rules, Clock.fixed(BEFORE, ZoneOffset.UTC));
    var next = new DailyMissionService(db, rules, Clock.fixed(AFTER, ZoneOffset.UTC));
    expect(prior.points(OWNER).equals(java.util.Map.of("DayPoint", 2, "WeekPoint", 2)), failures, "prior points");
    expect(next.points(OWNER).equals(java.util.Map.of("DayPoint", 0, "WeekPoint", 0)), failures,
        "next week leaked");
    expect(!prior.claim(OWNER, id).granted(), failures, "repeat must not pay again");
    expect(next.accept(OWNER, id) && next.claim(OWNER, id).gold() == 122, failures, "next real period");
    expect(next.points(OWNER).equals(java.util.Map.of("DayPoint", 2, "WeekPoint", 2)), failures,
        "next earned points");
  }

  private static void verifyAlternatives(Database db, DailyMissionRules rules, List<String> failures)
      throws Exception {
    var service = new DailyMissionService(db, rules, Clock.fixed(BEFORE, ZoneOffset.UTC));
    var ids = List.of("Either_Route");
    var first = service.acceptOnce(OWNER, ids).getFirst();
    expect(!first.completable() && first.remaining().equals(java.util.Map.of("Route_A", 2, "Route_B", 2)),
        failures, "original OR shape");
    service.record(OWNER, "observed_a1", DailyMissionRules.Event.STAGE_CLEAR, "Route_A");
    service.record(OWNER, "observed_a1", DailyMissionRules.Event.STAGE_CLEAR, "Route_A");
    var partial = service.acceptOnce(OWNER, ids).getFirst();
    expect(!partial.completable() && partial.remaining().get("Route_A") == 1, failures, "one distinct event");
    service.record(OWNER, "observed_a2", DailyMissionRules.Event.STAGE_CLEAR, "Route_A");
    var ready = service.acceptOnce(OWNER, ids).getFirst();
    expect(ready.completable() && ready.remaining().get("Route_B") == 2, failures, "OR not AND");
    expect(service.claim(OWNER, ids.getFirst()).gold() == 125, failures, "alternative exact wallet");
  }

  private static long stamp(Database db, String missionId, String column) throws Exception {
    // Only the two fixed ledger columns above are used by this fixture.
    String sql = "SELECT " + column + " FROM p4_daily_mission WHERE owner=? AND mission=?";
    try (var conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, OWNER);
      query.setString(2, missionId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new AssertionError("Missing daily mission " + missionId);
        }
        return rows.getLong(1);
      }
    }
  }

  private static void expect(boolean valid, List<String> failures, String label) {
    if (!valid) {
      failures.add(label);
    }
  }
}
