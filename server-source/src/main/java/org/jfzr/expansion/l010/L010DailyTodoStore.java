// 【模块职责】封装 L010 每日待办在既有 p4_daily_* 与角色表上的事务内读写 SQL。
// 【上游入口与下游输出】L010DailyTodoResetService 在 WriteTxn 内调用，读写任务、计数、证据与钱包余额。
// 【线程模型与不变量】所有写操作均由调用方外层 WriteTxn 控事务；绝不修改或删除已领取回执与 p4_daily_evidence。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更查询条件后运行 L010DailyTodoWorkflowTest 验证事务回滚与并发隔离。

package org.jfzr.expansion.l010;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.feature.FeatureDb;

/** Package-private SQL helper operating inside caller-owned WriteTxn boundaries. */
final class L010DailyTodoStore {
  private L010DailyTodoStore() {}

  record CharacterInfo(long id, String name, int level, long gold) {}

  static CharacterInfo loadCharacter(Connection connection, long owner) throws SQLException {
    if (owner <= 0) {
      throw new IllegalArgumentException("No selected character");
    }
    String sql = "SELECT name,level,gold FROM game_character WHERE id=? AND delete_at IS NULL";
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, owner);
      try (var rs = st.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("No active character");
        }
        return new CharacterInfo(owner, rs.getString(1), rs.getInt(2), rs.getLong(3));
      }
    }
  }

  static long deductGold(Connection connection, long owner, int cost) throws SQLException {
    if (cost <= 0) {
      throw new IllegalArgumentException("Gold cost must be positive");
    }
    String sql =
        "UPDATE game_character SET gold=gold-? WHERE id=? AND delete_at IS NULL AND gold>=?"
            + " RETURNING gold";
    try (var st = connection.prepareStatement(sql)) {
      st.setInt(1, cost);
      st.setLong(2, owner);
      st.setInt(3, cost);
      try (var rs = st.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  static long creditGold(Connection connection, long owner, int gain) throws SQLException {
    if (gain < 0) {
      throw new IllegalArgumentException("Gold reward cannot be negative");
    }
    if (gain == 0) {
      long current = loadCharacter(connection, owner).gold();
      if (current < 0L) {
        throw new IllegalArgumentException("Wallet cannot accept daily reward");
      }
      return current;
    }
    String sql =
        "UPDATE game_character SET gold=gold+? WHERE id=? AND delete_at IS NULL"
            + " AND gold BETWEEN 0 AND ? RETURNING gold";
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, gain);
      st.setLong(2, owner);
      st.setLong(3, Long.MAX_VALUE - gain);
      try (var rs = st.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Wallet cannot accept daily reward");
        }
        return rs.getLong(1);
      }
    }
  }

  static int countPrefix(Connection connection, long owner, String prefix, String period)
      throws SQLException {
    String sql =
        "SELECT count(*) FROM p4_daily_mission"
            + " WHERE owner=? AND period=? AND claimed_at IS NOT NULL AND mission LIKE ?";
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, owner);
      st.setString(2, period);
      st.setString(3, prefix + "%");
      try (var rs = st.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static void insertReceipt(
      Connection connection, long owner, String mission, String period, long epoch, int points)
      throws SQLException {
    String sql =
        "INSERT INTO p4_daily_mission(owner,mission,period,accepted_at,claimed_at,points)"
            + " VALUES(?,?,?,?,?,?) ON CONFLICT(owner,mission,period) DO NOTHING";
    if (update(connection, sql, owner, mission, period, epoch, epoch, points) != 1) {
      throw new SQLException("Daily receipt already exists: " + mission);
    }
  }

  static int insertActive(
      Connection connection, long owner, String mission, String period, Instant now)
      throws SQLException {
    String sql =
        "INSERT INTO p4_daily_mission(owner,mission,period,accepted_at) VALUES(?,?,?,?)"
            + " ON CONFLICT(owner,mission,period) DO NOTHING";
    return update(connection, sql, owner, mission, period, now.getEpochSecond());
  }

  static Set<String> listUnclaimedForPeriod(Connection connection, long owner, String period)
      throws SQLException {
    String sql =
        "SELECT mission FROM p4_daily_mission"
            + " WHERE owner=? AND period=? AND claimed_at IS NULL ORDER BY mission";
    var result = new LinkedHashSet<String>();
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, owner);
      st.setString(2, period);
      try (var rs = st.executeQuery()) {
        while (rs.next()) {
          result.add(rs.getString(1));
        }
      }
    }
    return result;
  }

  static int deleteUnclaimedForPeriod(Connection connection, long owner, String period)
      throws SQLException {
    return update(
        connection,
        "DELETE FROM p4_daily_mission WHERE owner=? AND period=? AND claimed_at IS NULL",
        owner,
        period);
  }

  static boolean isClaimed(Connection connection, long owner, String mission, String period)
      throws SQLException {
    return exists(
        connection,
        "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND period=? AND claimed_at IS"
            + " NOT NULL",
        owner,
        mission,
        period);
  }

  static boolean isUnclaimed(Connection connection, long owner, String mission, String period)
      throws SQLException {
    return exists(
        connection,
        "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND period=? AND claimed_at IS"
            + " NULL",
        owner,
        mission,
        period);
  }

  static boolean completionExists(Connection connection, long owner, String mission)
      throws SQLException {
    return exists(
        connection,
        "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND claimed_at IS NOT NULL",
        owner,
        mission);
  }

  static void recordMissionClaim(
      Connection connection,
      long owner,
      String mission,
      String period,
      long epoch,
      int points,
      boolean accepted)
      throws SQLException {
    if (!accepted) {
      insertReceipt(connection, owner, mission, period, epoch, points);
      return;
    }
    String sql =
        "UPDATE p4_daily_mission SET claimed_at=?,points=?"
            + " WHERE owner=? AND mission=? AND period=? AND claimed_at IS NULL";
    if (update(connection, sql, epoch, points, owner, mission, period) != 1) {
      throw new SQLException("Daily claim state changed");
    }
  }

  static TreeMap<String, Integer> remainingTargets(
      Connection connection, long owner, String mission, String period, DailyMissionRules.Rule rule)
      throws SQLException {
    var remaining = new TreeMap<>(rule.targets());
    String sql =
        "SELECT target,count FROM p4_daily_counter WHERE owner=? AND mission=? AND period=?";
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, owner);
      st.setString(2, mission);
      st.setString(3, period);
      try (var rs = st.executeQuery()) {
        while (rs.next()) {
          int actual = rs.getInt(2);
          remaining.computeIfPresent(rs.getString(1), (k, needed) -> Math.max(0, needed - actual));
        }
      }
    }
    return remaining;
  }

  static int insertEvidence(Connection connection, long owner, String eventId) throws SQLException {
    return update(
        connection,
        "INSERT INTO p4_daily_evidence(owner,event_id) VALUES(?,?)"
            + " ON CONFLICT(owner,event_id) DO NOTHING",
        owner,
        eventId);
  }

  static void incrementCounter(
      Connection connection, long owner, String mission, String period, String target, int cap)
      throws SQLException {
    update(
        connection,
        "INSERT INTO p4_daily_counter(owner,mission,period,target,count) VALUES(?,?,?,?,1)"
            + " ON CONFLICT(owner,mission,period,target) DO UPDATE SET count=min(count+1,?)",
        owner,
        mission,
        period,
        target,
        cap);
  }

  static int[] rawPoints(Connection connection, long owner, LocalDate day) throws SQLException {
    String sql =
        "SELECT coalesce(sum(CASE WHEN claimed_at>=? AND claimed_at<? THEN points ELSE 0 END),0),"
            + " coalesce(sum(points),0) FROM p4_daily_mission"
            + " WHERE owner=? AND claimed_at>=? AND claimed_at<?";
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, DailyGrants.dayStartEpochSecond(day));
      st.setLong(2, DailyGrants.nextDayStartEpochSecond(day));
      st.setLong(3, owner);
      st.setLong(4, DailyGrants.weekStartEpochSecond(day));
      st.setLong(5, DailyGrants.nextWeekStartEpochSecond(day));
      try (var rs = st.executeQuery()) {
        rs.next();
        return new int[] {rs.getInt(1), rs.getInt(2)};
      }
    }
  }

  static DailyMissionService.Achievement readAchievement(
      Connection connection, DailyMissionRules rules, long owner, LocalDate day)
      throws SQLException {
    int[] pts = rawPoints(connection, owner, day);
    int dayCap = Math.max(5, rules.maxDailyBoxPoints());
    int weekCap = Math.max(7, rules.maxWeeklyBoxPoints());
    String weekPeriod = "W:" + DailyGrants.businessWeek(day);
    int weekClaimed = countPrefix(connection, owner, "WEEKLY_BOX:", weekPeriod);
    int resets = countPrefix(connection, owner, "USER_RESET:", day.toString());
    return new DailyMissionService.Achievement(
        Math.min(dayCap, pts[0]), Math.min(weekCap, pts[1]), weekClaimed, resets, weekClaimed > 0);
  }

  static DailyMissionService.Claimed grantReward(
      Connection connection, long owner, String xpKey, DailyMissionRules.Reward reward)
      throws Exception {
    var grants = new ArrayList<FeatureDb.InventoryChange>();
    for (var entry : reward.items().entrySet()) {
      grants.addAll(RewardInventory.give(connection, owner, entry.getKey(), entry.getValue()));
    }
    long gold = creditGold(connection, owner, reward.gold());
    CharacterProgressionDao.Change xp =
        reward.xp() == 0
            ? null
            : CharacterProgressionDao.grant(connection, owner, xpKey, reward.xp(), "DAILY_TODO");
    return new DailyMissionService.Claimed(true, gold, xp, List.copyOf(grants));
  }

  static List<L010DailyTodoWireCodec.ConditionSnapshot> snapshotActiveForDay(
      Connection connection, DailyMissionRules rules, long owner, int level, LocalDate day)
      throws SQLException {
    String dayPeriod = day.toString();
    String weekPeriod = "W:" + DailyGrants.businessWeek(day);
    String sql =
        "SELECT mission,period FROM p4_daily_mission"
            + " WHERE owner=? AND claimed_at IS NULL AND period IN (?,?,?)"
            + " ORDER BY period,mission";
    var out = new ArrayList<L010DailyTodoWireCodec.ConditionSnapshot>();
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, owner);
      st.setString(2, "ONCE");
      st.setString(3, dayPeriod);
      st.setString(4, weekPeriod);
      try (var rs = st.executeQuery()) {
        while (rs.next()) {
          String id = rs.getString(1);
          String period = rs.getString(2);
          var rule = rules.rules().get(id);
          if (rule == null) {
            continue;
          }
          out.add(buildSnapshot(connection, owner, level, period, rule));
        }
      }
    }
    return List.copyOf(out);
  }

  static L010DailyTodoWireCodec.ConditionSnapshot buildSnapshot(
      Connection connection, long owner, int level, String period, DailyMissionRules.Rule rule)
      throws SQLException {
    var remaining = remainingTargets(connection, owner, rule.id(), period, rule);
    boolean completable =
        rule.event() == null
            ? (level >= rule.completeLevel() && level <= rule.completeMaxLevel())
            : remaining.containsValue(0);
    var state = new DailyMissionService.State(rule.id(), completable, Map.copyOf(remaining));
    return L010DailyTodoWireCodec.ConditionSnapshot.fromState(state, rule);
  }

  static boolean exists(Connection connection, String sql, Object... args) throws SQLException {
    try (var st = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        st.setObject(i + 1, args[i]);
      }
      try (var rs = st.executeQuery()) {
        return rs.next();
      }
    }
  }

  static int update(Connection connection, String sql, Object... args) throws SQLException {
    try (var st = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        st.setObject(i + 1, args[i]);
      }
      return st.executeUpdate();
    }
  }
}
