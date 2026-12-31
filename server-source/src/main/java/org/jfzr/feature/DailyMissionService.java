// 【模块职责】累计本地日常任务的真实事件并处理领取。
// 【上游入口与下游输出】DailyMissionSync 与授权业务事件提供规则、日期、角色与进度。
// 【线程模型与不变量】日切依赖注入时钟；客户端完成声明不能替代事件计数。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更领奖需覆盖错误角色、未满条件及重复领取。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;

/**
 * Local authoritatively-counted daily missions; never accept a reported completion as a gameplay
 * event.
 */
public final class DailyMissionService {
  private final Database db;
  private final DailyMissionRules rules;
  private final Clock clock;

  public DailyMissionService(Database db, DailyMissionRules rules, Clock clock) {
    this.db = Objects.requireNonNull(db);
    this.rules = Objects.requireNonNull(rules);
    this.clock = Objects.requireNonNull(clock);
  }

  Instant now() {
    return clock.instant();
  }

  public LocalDate currentDay() {
    return DailyGrants.businessDay(clock.instant());
  }

  public LocalDate currentWeek() {
    return DailyGrants.businessWeek(currentDay());
  }

  public record Claimed(
      boolean granted,
      long gold,
      CharacterProgressionDao.Change experience,
      List<FeatureDb.InventoryChange> items) {}

  public record State(String id, boolean completable, Map<String, Integer> remaining) {}

  public record Achievement(
      int dayPoint,
      int weekPoint,
      int weekReward,
      int userResetCount,
      boolean weeklyRewardReceived) {}

  public boolean isOnce(String id) {
    var rule = rules.rules().get(id);
    return rule != null && rule.period() == DailyMissionRules.Period.ONCE;
  }

  public boolean isDailyBox(String id) {
    return id != null && rules.dailyBoxes().stream().anyMatch(box -> box.id().equals(id));
  }

  private static java.util.TreeMap<String, Integer> remainingTargets(
      Connection connection, long owner, String id, String period, DailyMissionRules.Rule rule)
      throws SQLException {
    var remaining = new java.util.TreeMap<>(rule.targets());
    try (var findP =
        connection.prepareStatement(
            """
            SELECT target,count FROM p4_daily_counter WHERE owner=? AND mission=? AND period=?
            """)) {
      findP.setLong(1, owner);
      findP.setString(2, id);
      findP.setString(3, period);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          int actual = rows.getInt(2);
          remaining.computeIfPresent(rows.getString(1), (ignored, needed) -> Math.max(0, needed - actual));
        }
      }
    }
    return remaining;
  }

  public List<State> acceptOnce(long owner, List<String> requests) throws SQLException {
    requireEnabled();
    if (requests.size() > 128) {
      throw new IllegalArgumentException("Too many daily missions");
    }

    var accepted = new ArrayList<State>();
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      var now = clock.instant();
      var day = DailyGrants.businessDay(now);
      int level = level(connection, owner);
      for (String id : new LinkedHashSet<>(requests)) {
        if (!isOnce(id)) {
          continue;
        }

        var rule = requireRule(id);
        if (!isEligible(connection, owner, rule, level, day)) {
          continue;
        }

        var period = key(day, rule);
        if (isClaimed(connection, owner, id, period)) {
          continue;
        }

        insertActive(connection, owner, rule.id(), period, now);
        var remaining = remainingTargets(connection, owner, id, period, rule);
        boolean completable = rule.event() == null
            ? withinCompletionLevel(rule, level) : remaining.containsValue(0);
        accepted.add(new State(id, completable, Map.copyOf(remaining)));
      }
      txn.commit();
    }
    return List.copyOf(accepted);
  }

  public boolean accept(long owner, String id) throws SQLException {
    requireEnabled();
    var rule = requireRule(id);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      var now = clock.instant();
      var day = DailyGrants.businessDay(now);
      int level = level(connection, owner);
      if (!matchesLevelAndDay(rule, level, day)) {
        throw new IllegalArgumentException("Daily mission is not available");
      }
      if (!isEligible(connection, owner, rule, level, day)) {
        throw new IllegalArgumentException("Daily mission prerequisite is not complete");
      }
      int result = insertActive(connection, owner, rule.id(), key(day, rule), now);
      txn.commit();
      return result == 1;
    }
  }

  public int ensurePeriodicActive(long owner) throws SQLException {
    requireEnabled();
    try (var connection = db.open(); var txn = new WriteTxn(connection)) {
      int inserted = ensurePeriodicActive(connection, owner, clock.instant());
      txn.commit();
      return inserted;
    }
  }

  int ensurePeriodicActive(Connection connection, long owner, Instant now) throws SQLException {
    requireEnabled();
    LocalDate day = DailyGrants.businessDay(now);
    int level = level(connection, owner);
    int inserted = 0;
    for (DailyMissionRules.Rule rule : rules.rules().values()) {
      if (!isPeriodicActivatable(rule)) {
        continue;
      }
      String period = key(day, rule);
      if (isClaimed(connection, owner, rule.id(), period)
          || !isEligible(connection, owner, rule, level, day)) {
        continue;
      }
      inserted += insertActive(connection, owner, rule.id(), period, now);
    }
    return inserted;
  }

  /**
   * eventId is allocated from a durable server observation, never supplied by a player's packet.
   */
  public void record(long owner, String eventId, DailyMissionRules.Event kind, String subject)
      throws SQLException {
    try (var connection = db.open(); var txn = new WriteTxn(connection)) {
      record(connection, owner, eventId, kind, subject);
      txn.commit();
    }
  }

  /** Apply the evidence and counters under the caller's existing settlement transaction. */
  public void record(Connection connection, long owner, String eventId, DailyMissionRules.Event kind,
      String subject) throws SQLException {
    requireEnabled();
    P4Sdb.id(eventId);
    if (!"*".equals(subject)) {
      P4Sdb.id(subject);
    }

    var now = clock.instant();
    var day = DailyGrants.businessDay(now);
    var eligible = collectEligibleRules(connection, owner, kind, subject, now, day);
    if (eligible.isEmpty()
        || change(
                connection,
                "INSERT INTO p4_daily_evidence(owner,event_id) VALUES(?,?) ON CONFLICT(owner,event_id) DO NOTHING",
                owner,
                eventId)
            != 1) {
      return;
    }
    for (var rule : eligible) {
      String target = rule.targets().containsKey(subject) ? subject : "*";
      change(
          connection,
          "INSERT INTO p4_daily_counter(owner,mission,period,target,count) VALUES(?,?,?,?,1)"
              + " ON CONFLICT(owner,mission,period,target) DO UPDATE SET count=min(count+1,?)",
          owner,
          rule.id(),
          key(day, rule),
          target,
          rule.targets().get(target));
    }
  }

  private List<DailyMissionRules.Rule> collectEligibleRules(
      Connection connection,
      long owner,
      DailyMissionRules.Event kind,
      String subject,
      Instant now,
      LocalDate day)
      throws SQLException {
    Integer cachedLevel = null;
    var eligible = new ArrayList<DailyMissionRules.Rule>();
    for (DailyMissionRules.Rule rule : rules.rules().values()) {
      if (rule.event() != kind
          || !(rule.targets().containsKey("*") || rule.targets().containsKey(subject))) {
        continue;
      }
      String period = key(day, rule);
      if (unclaimed(connection, owner, rule.id(), period)) {
        eligible.add(rule);
        continue;
      }
      if (!isPeriodicActivatable(rule) || isClaimed(connection, owner, rule.id(), period)) {
        continue;
      }
      if (cachedLevel == null) {
        cachedLevel = level(connection, owner);
      }
      if (isEligible(connection, owner, rule, cachedLevel, day)) {
        insertActive(connection, owner, rule.id(), period, now);
        eligible.add(rule);
      }
    }
    return eligible;
  }

  public Claimed claim(long owner, String id) throws Exception {
    requireEnabled();
    var rule = requireRule(id);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      var now = clock.instant();
      LocalDate day = DailyGrants.businessDay(now);
      String period = key(day, rule);
      int level = level(connection, owner);
      if (isClaimed(connection, owner, id, period)) {
        txn.commit();
        return new Claimed(false, -1, null, List.of());
      }
      boolean accepted = unclaimed(connection, owner, id, period);
      if (!accepted && !isPointRule(rule)) {
        throw new IllegalArgumentException("Daily mission is not claimable");
      }
      if (!accepted && !isEligible(connection, owner, rule, level, day)) {
        throw new IllegalArgumentException("Daily mission is not available");
      }
      if (!complete(connection, owner, rule, period, level, day)) {
        throw new IllegalArgumentException("Daily mission is not claimable");
      }
      recordMissionReceipt(connection, owner, id, period, now.getEpochSecond(), rule.reward().points(), accepted);
      var granted = DailyGrants.grantReward(connection, owner, "p4-daily:" + period + ":" + id, rule.reward());
      txn.commit();
      return granted;
    }
  }

  public Claimed claimDailyBox(long owner, String boxId) throws Exception {
    requireEnabled();
    var box = rules.dailyBoxes().stream().filter(b -> b.id().equals(boxId)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Unsupported daily box"));
    try (var connection = db.open(); var txn = new WriteTxn(connection)) {
      var now = clock.instant();
      LocalDate day = DailyGrants.businessDay(now);
      level(connection, owner);
      String period = day.toString();
      String receipt = "DAILY_BOX:" + box.id();
      if (isClaimed(connection, owner, receipt, period)) {
        txn.commit();
        return new Claimed(false, -1, null, List.of());
      }
      if (DailyGrants.rawPoints(connection, owner, day)[0] < box.requiredPoints()) {
        throw new IllegalArgumentException("Daily box threshold not reached");
      }
      DailyGrants.insertClaimed(connection, owner, receipt, period, now.getEpochSecond(), 0);
      var granted = DailyGrants.grantReward(connection, owner, "p4-daily-box:" + period + ":" + box.id(), box.reward());
      txn.commit();
      return granted;
    }
  }

  public Claimed claimWeeklyReward(long owner) throws Exception {
    requireEnabled();
    if (rules.weeklyBoxes().isEmpty()) {
      throw new IllegalArgumentException("Weekly reward is not configured");
    }
    try (var connection = db.open(); var txn = new WriteTxn(connection)) {
      var now = clock.instant();
      LocalDate day = DailyGrants.businessDay(now);
      String weekPeriod = "W:" + DailyGrants.businessWeek(day);
      level(connection, owner);
      var pending = unlockedPendingWeeklyBoxes(connection, owner, day, weekPeriod);
      if (pending.isEmpty()) {
        txn.commit();
        return new Claimed(false, -1, null, List.of());
      }
      for (var box : pending) {
        DailyGrants.insertClaimed(connection, owner, "WEEKLY_BOX:" + box.id(), weekPeriod, now.getEpochSecond(), 0);
      }
      String xpKey = "p4-daily-week:" + weekPeriod + ":" + pending.getLast().id();
      var granted = DailyGrants.grantReward(connection, owner, xpKey, DailyMissionRules.mergeRewards(pending));
      txn.commit();
      return granted;
    }
  }

  public boolean resetDaily(long owner) throws SQLException {
    requireEnabled();
    if (rules.maxUserResetCount() <= 0) {
      return false;
    }
    try (var connection = db.open(); var txn = new WriteTxn(connection)) {
      var now = clock.instant();
      String period = DailyGrants.businessDay(now).toString();
      level(connection, owner);
      int used = DailyGrants.countPrefix(connection, owner, "USER_RESET:", period);
      if (used >= rules.maxUserResetCount()) {
        txn.commit();
        return false;
      }
      DailyGrants.insertClaimed(connection, owner, "USER_RESET:" + (used + 1), period, now.getEpochSecond(), 0);
      change(connection, "DELETE FROM p4_daily_mission WHERE owner=? AND period=? AND claimed_at IS NULL",
          owner, period);
      ensurePeriodicActive(connection, owner, now);
      txn.commit();
      return true;
    }
  }

  private List<DailyMissionRules.AchievementBox> unlockedPendingWeeklyBoxes(
      Connection connection, long owner, LocalDate day, String weekPeriod) throws SQLException {
    int weekPoint = DailyGrants.rawPoints(connection, owner, day)[1];
    var pending = new ArrayList<DailyMissionRules.AchievementBox>();
    int unlocked = 0;
    for (var box : rules.weeklyBoxes()) {
      if (weekPoint >= box.requiredPoints()) {
        unlocked++;
        if (!isClaimed(connection, owner, "WEEKLY_BOX:" + box.id(), weekPeriod)) {
          pending.add(box);
        }
      }
    }
    if (unlocked == 0) {
      throw new IllegalArgumentException("Weekly reward threshold not reached");
    }
    return pending;
  }

  private static boolean isPointRule(DailyMissionRules.Rule rule) {
    return rule.event() == DailyMissionRules.Event.DAY_POINT
        || rule.event() == DailyMissionRules.Event.WEEK_POINT;
  }

  private static boolean isPeriodicActivatable(DailyMissionRules.Rule rule) {
    return (rule.period() == DailyMissionRules.Period.DAY
            || rule.period() == DailyMissionRules.Period.WEEK)
        && !isPointRule(rule);
  }

  private static boolean matchesLevelAndDay(DailyMissionRules.Rule rule, int level, LocalDate day) {
    return level >= rule.minLevel()
        && level <= rule.maxLevel()
        && (rule.days().isEmpty() || rule.days().contains(day.getDayOfWeek()));
  }

  static boolean isEligible(
      Connection connection, long owner, DailyMissionRules.Rule rule, int level, LocalDate day)
      throws SQLException {
    return matchesLevelAndDay(rule, level, day)
        && (rule.prerequisite().isBlank() || completionExists(connection, owner, rule.prerequisite()));
  }

  private static int insertActive(
      Connection connection, long owner, String id, String period, Instant now) throws SQLException {
    return change(
        connection,
        "INSERT INTO p4_daily_mission(owner,mission,period,accepted_at) VALUES(?,?,?,?)"
            + " ON CONFLICT(owner,mission,period) DO NOTHING",
        owner,
        id,
        period,
        now.getEpochSecond());
  }

  private static void recordMissionReceipt(
      Connection connection, long owner, String id, String period, long epoch, int points, boolean accepted)
      throws SQLException {
    if (!accepted) {
      DailyGrants.insertClaimed(connection, owner, id, period, epoch, points);
      return;
    }
    String sql = "UPDATE p4_daily_mission SET claimed_at=?,points=? WHERE owner=? AND mission=? AND period=? AND claimed_at IS NULL";
    if (change(connection, sql, epoch, points, owner, id, period) != 1) {
      throw new SQLException("Daily claim state changed");
    }
  }

  private static boolean withinCompletionLevel(DailyMissionRules.Rule rule, int level) {
    return level >= rule.completeLevel() && level <= rule.completeMaxLevel();
  }

  private boolean complete(
      Connection connection, long owner, DailyMissionRules.Rule rule, String key, int level, LocalDate day)
      throws SQLException {
    if (rule.event() == null) {
      return withinCompletionLevel(rule, level);
    }
    if (isPointRule(rule)) {
      int required = rule.targets().getOrDefault("*", Integer.MAX_VALUE);
      int[] pts = DailyGrants.rawPoints(connection, owner, day);
      int actual = rule.event() == DailyMissionRules.Event.WEEK_POINT ? pts[1] : pts[0];
      return actual >= required;
    }
    // Stage alternatives are OR in the registered XML, not an all-targets requirement.
    return remainingTargets(connection, owner, rule.id(), key, rule).containsValue(0);
  }

  public Map<String, Integer> points(long owner) throws SQLException {
    var state = achievement(owner);
    return Map.of("DayPoint", state.dayPoint(), "WeekPoint", state.weekPoint());
  }

  /** Fixed-cap role-entry frame, evaluated through the requested day's cutoff (never future days). */
  public static Map<String, Integer> pointsAt(Database db, long owner, Instant now) throws SQLException {
    LocalDate day = DailyGrants.businessDay(now);
    try (var connection = db.open()) {
      int[] values = DailyGrants.rawPoints(connection, owner, day, DailyGrants.nextDayStartEpochSecond(day));
      return Map.of("DayPoint", Math.min(5, values[0]), "WeekPoint", Math.min(7, values[1]));
    }
  }

  public Achievement achievement(long owner) throws SQLException {
    LocalDate day = currentDay();
    String weekPeriod = "W:" + DailyGrants.businessWeek(day);
    try (var connection = db.open()) {
      int[] pts = DailyGrants.rawPoints(connection, owner, day);
      int dayCap = Math.max(5, rules.maxDailyBoxPoints());
      int weekCap = Math.max(7, rules.maxWeeklyBoxPoints());
      int weekClaimed = DailyGrants.countPrefix(connection, owner, "WEEKLY_BOX:", weekPeriod);
      int resets = DailyGrants.countPrefix(connection, owner, "USER_RESET:", day.toString());
      return new Achievement(
          Math.min(dayCap, pts[0]), Math.min(weekCap, pts[1]), weekClaimed, resets, weekClaimed > 0);
    }
  }

  private static int level(Connection connection, long owner) throws SQLException {
    if (owner <= 0) {
      throw new IllegalArgumentException("No selected character");
    }

    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT level FROM game_character WHERE id=? AND delete_at IS NULL")) {
      findGameCharacter.setLong(1, owner);
      try (var row = findGameCharacter.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("No active character");
        }

        return row.getInt(1);
      }
    }
  }

  private static boolean completionExists(Connection connection, long owner, String id)
      throws SQLException {
    return exists(
        connection,
        "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND claimed_at IS NOT NULL",
        owner,
        id);
  }

  private static boolean unclaimed(Connection connection, long owner, String id, String key)
      throws SQLException {
    return exists(
        connection,
        "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND period=? AND claimed_at IS"
            + " NULL",
        owner,
        id,
        key);
  }

  private static boolean isClaimed(Connection connection, long owner, String id, String key)
      throws SQLException {
    return exists(
        connection,
        "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND period=? AND claimed_at IS"
            + " NOT NULL",
        owner,
        id,
        key);
  }

  static boolean exists(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }

      try (var rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  static int change(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }

      return statement.executeUpdate();
    }
  }

  private static String key(LocalDate day, DailyMissionRules.Rule rule) {
    return switch (rule.period()) {
      case ONCE -> "ONCE";
      case DAY -> day.toString();
      case WEEK -> "W:" + DailyGrants.businessWeek(day);
    };
  }

  private DailyMissionRules.Rule requireRule(String id) {
    var rule = rules.rules().get(id);
    if (rule == null) {
      throw new IllegalArgumentException("Unsupported local daily mission");
    }

    return rule;
  }

  private void requireEnabled() {
    if (!db.solo().enabled()) {
      throw new IllegalArgumentException("Local daily missions are disabled");
    }
  }
}
