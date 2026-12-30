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
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.RewardInventory;

/**
 * Local authoritatively-counted daily missions; never accept a reported completion as a gameplay
 * event.
 */
public final class DailyMissionService {
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private final Database db;
  private final DailyMissionRules rules;
  private final Clock clock;

  public DailyMissionService(Database db, DailyMissionRules rules, Clock clock) {
    this.db = Objects.requireNonNull(db);
    this.rules = Objects.requireNonNull(rules);
    this.clock = Objects.requireNonNull(clock);
  }

  public LocalDate currentDay() {
    return businessDay(clock.instant());
  }

  private static LocalDate businessDay(Instant time) {
    return time.atZone(SERVER_ZONE).minusHours(6).toLocalDate();
  }

  public record Claimed(
      boolean granted,
      long gold,
      CharacterProgressionDao.Change experience,
      List<FeatureDb.InventoryChange> items) {}

  public record State(String id, boolean completable, Map<String, Integer> remaining) {}

  public boolean isOnce(String id) {
    var rule = rules.rules().get(id);
    return rule != null && rule.period() == DailyMissionRules.Period.ONCE;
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
      var day = businessDay(now);
      int level = level(connection, owner);
      for (String id : new LinkedHashSet<>(requests)) {
        if (!isOnce(id)) {
          continue;
        }

        var rule = requireRule(id);
        if (level < rule.minLevel()
            || level > rule.maxLevel()
            || !rule.days().isEmpty() && !rule.days().contains(day.getDayOfWeek())
            || !rule.prerequisite().isBlank()
                && !completionExists(connection, owner, rule.prerequisite())) {
          continue;
        }

        var period = key(day, rule);
        if (isClaimed(connection, owner, id, period)) {
          continue;
        }

        change(
            connection,
            """
            INSERT INTO p4_daily_mission(owner,mission,period,accepted_at) VALUES(?,?,?,?)
            ON CONFLICT(owner,mission,period) DO NOTHING
            """,
            owner,
            rule.id(),
            period,
            now.getEpochSecond());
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
      var day = businessDay(now);
      int level = level(connection, owner);
      if (level < rule.minLevel()
          || level > rule.maxLevel()
          || !rule.days().isEmpty() && !rule.days().contains(day.getDayOfWeek())) {
        throw new IllegalArgumentException("Daily mission is not available");
      }
      if (!rule.prerequisite().isBlank()
          && !completionExists(connection, owner, rule.prerequisite())) {
        throw new IllegalArgumentException("Daily mission prerequisite is not complete");
      }
      int result =
          change(
              connection,
              """
              INSERT INTO p4_daily_mission(owner,mission,period,accepted_at) VALUES(?,?,?,?)
              ON CONFLICT(owner,mission,period) DO NOTHING
              """,
              owner,
              rule.id(),
              key(day, rule),
              now.getEpochSecond());
      txn.commit();
      return result == 1;
    }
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

    var day = currentDay();
    var eligible = new ArrayList<DailyMissionRules.Rule>();
    for (DailyMissionRules.Rule rule : rules.rules().values()) {
      if (rule.event() != kind
          || !(rule.targets().containsKey("*") || rule.targets().containsKey(subject))) {
        continue;
      }

      if (unclaimed(connection, owner, rule.id(), key(day, rule))) {
        eligible.add(rule);
      }
    }
    if (!eligible.isEmpty()
        && change(
                connection,
                """
                INSERT INTO p4_daily_evidence(owner,event_id) VALUES(?,?) ON CONFLICT(owner,event_id) DO NOTHING
                """,
                owner,
                eventId)
            == 1) {
      for (var rule : eligible) {
        String target = rule.targets().containsKey(subject) ? subject : "*";
        change(
            connection,
            """
            INSERT INTO p4_daily_counter(owner,mission,period,target,count) VALUES(?,?,?,?,1)
            ON CONFLICT(owner,mission,period,target) DO UPDATE SET count=min(count+1,?)
            """,
            owner,
            rule.id(),
            key(day, rule),
            target,
            rule.targets().get(target));
      }
    }
  }

  public Claimed claim(long owner, String id) throws Exception {
    requireEnabled();
    var rule = requireRule(id);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      var now = clock.instant();
      String period = key(businessDay(now), rule);
      int level = level(connection, owner);
      if (isClaimed(connection, owner, id, period)) {
        txn.commit();
        return new Claimed(false, -1, null, List.of());
      }
      if (!unclaimed(connection, owner, id, period)
          || !complete(connection, owner, rule, period, level)) {
        throw new IllegalArgumentException("Daily mission is not claimable");
      }
      var reward = rule.reward();
      var grants = new ArrayList<FeatureDb.InventoryChange>();
      for (var entry : reward.items().entrySet()) {
        grants.addAll(RewardInventory.give(connection, owner, entry.getKey(), entry.getValue()));
      }
      long gold = wallet(connection, owner, reward.gold());
      CharacterProgressionDao.Change xp =
          reward.xp() == 0
              ? null
              : CharacterProgressionDao.grant(
                  connection, owner, "p4-daily:" + period + ":" + id, reward.xp(), "DAILY_TODO");
      if (change(
              connection,
              """
              UPDATE p4_daily_mission SET claimed_at=?,points=? WHERE owner=? AND mission=? AND period=?
              AND claimed_at IS NULL
              """,
              now.getEpochSecond(),
              reward.points(),
              owner,
              id,
              period)
          != 1) {
        throw new SQLException("Daily claim state changed");
      }
      txn.commit();
      return new Claimed(true, gold, xp, List.copyOf(grants));
    }
  }

  private static boolean withinCompletionLevel(DailyMissionRules.Rule rule, int level) {
    return level >= rule.completeLevel() && level <= rule.completeMaxLevel();
  }

  private boolean complete(
      Connection connection, long owner, DailyMissionRules.Rule rule, String key, int level)
      throws SQLException {
    if (rule.event() == null) {
      return withinCompletionLevel(rule, level);
    }

    // Stage alternatives are OR in the registered XML, not an all-targets requirement.
    return remainingTargets(connection, owner, rule.id(), key, rule).containsValue(0);
  }

  private static long wallet(Connection connection, long owner, int gain) throws SQLException {
    try (var updateGameCharacter =
        connection.prepareStatement(
            """
            UPDATE game_character SET gold=gold+? WHERE id=? AND delete_at IS NULL AND gold BETWEEN 0 AND ?
            RETURNING gold
            """)) {
      updateGameCharacter.setInt(1, gain);
      updateGameCharacter.setLong(2, owner);
      updateGameCharacter.setInt(3, Integer.MAX_VALUE - gain);
      try (var row = updateGameCharacter.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("Wallet cannot accept daily reward");
        }

        return row.getLong(1);
      }
    }
  }

  public Map<String, Integer> points(long owner) throws SQLException {
    return pointsAt(db, owner, clock.instant());
  }

  public static Map<String, Integer> pointsAt(Database db, long owner, Instant now) throws SQLException {
    LocalDate day = businessDay(now);
    LocalDate week =
        day.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.THURSDAY));
    try (var connection = db.open();
        var statement =
            connection.prepareStatement(
                """
                SELECT coalesce(sum(CASE WHEN claimed_at>=? THEN points ELSE 0 END),0),coalesce(sum(points),0)
                FROM p4_daily_mission WHERE owner=? AND claimed_at>=? AND claimed_at<?
                """)) {
      statement.setLong(1, dailyBoundary(day));
      statement.setLong(2, owner);
      statement.setLong(3, dailyBoundary(week));
      statement.setLong(4, dailyBoundary(day.plusDays(1)));
      try (var row = statement.executeQuery()) {
        row.next();
        return Map.of(
            "DayPoint", Math.min(5, row.getInt(1)), "WeekPoint", Math.min(7, row.getInt(2)));
      }
    }
  }

  private static long dailyBoundary(LocalDate day) {
    return day.atTime(6, 0).atZone(SERVER_ZONE).toEpochSecond();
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
    return rule.period() == DailyMissionRules.Period.ONCE ? "ONCE" : day.toString();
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
