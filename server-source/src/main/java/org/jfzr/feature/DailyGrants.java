// 【模块职责】按业务日计算登录发放和账号等级奖励。
// 【上游入口与下游输出】FeatureService 登录流驱动，以持久规则及账号状态确认是否应发。
// 【线程模型与不变量】同账号同业务日区分重复登录，不能以日历刷新代替事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改日切前测试跨时区、重复进入和实际到账。

package org.jfzr.feature;

import java.time.Clock;
import java.time.Instant;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DailyGrants {
  private static final Logger log = LoggerFactory.getLogger(DailyGrants.class);
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  static final LocalTime CUT = LocalTime.of(6, 0);
  static final DayOfWeek WEEKLY_RESET_DAY = DayOfWeek.THURSDAY;
  private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  public static final int DAILY_REVIVE = 3;

  private DailyGrants() {}

  public static LocalDate businessDay() {
    return businessDay(now());
  }

  public static LocalDate businessDay(Instant instant) {
    return instant.atZone(ZONE).minusHours(CUT.getHour()).toLocalDate();
  }

  public static LocalDate businessWeek(LocalDate day) {
    return day.with(TemporalAdjusters.previousOrSame(WEEKLY_RESET_DAY));
  }

  public static LocalDate businessWeek(Instant instant) {
    return businessWeek(businessDay(instant));
  }

  public static long dayStartEpochSecond(LocalDate day) {
    return day.atTime(CUT).atZone(ZONE).toEpochSecond();
  }

  public static long nextDayStartEpochSecond(LocalDate day) {
    return dayStartEpochSecond(day.plusDays(1));
  }

  public static long weekStartEpochSecond(LocalDate day) {
    return dayStartEpochSecond(businessWeek(day));
  }

  public static long nextWeekStartEpochSecond(LocalDate day) {
    return dayStartEpochSecond(businessWeek(day).plusWeeks(1));
  }

  static LocalDateTime now() {
    return ZonedDateTime.now(ZONE).toLocalDateTime();
  }

  public static LocalDate businessDay(LocalDateTime stamp) {
    LocalDate date = stamp.toLocalDate();
    return stamp.toLocalTime().isBefore(CUT) ? date.minusDays(1) : date;
  }

  static LocalDate recordedDay(String time) {
    try {
      LocalDateTime stamp = FeaturePackets.parseExpire(time);
      return stamp == null ? null : businessDay(stamp);
    } catch (java.time.DateTimeException invalidDate) {
      return null;
    }
  }

  public static void accountLevel(
      FeatureService featureService, FeatureDb featureDb, long accountLevelId) {
    if (accountLevelId > 0L && featureService != null && featureDb != null) {
      try {
        LocalDateTime stamp = now();
        accountLevel(featureService, featureDb, accountLevelId, stamp);
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[daily] \u8d26\u53f7\u7ea7(\u767b\u5f55\u671f)\u5904\u7406\u5931\u8d25 account={}",
            accountLevelId,
            runtimeException);
      }
    }
  }

  static boolean accountLevel(
      FeatureService service, FeatureDb db, long account, LocalDateTime stamp) {
    try (Connection connection = db.database().open();
        WriteTxn tx = new WriteTxn(connection)) {
      LocalDate recorded = recordedDay(DailyReviveStore.dailyTime(connection, "account", account));
      if (recorded != null && !recorded.isBefore(businessDay(stamp))) {
        return false;
      }
      if (!service.dailyVip(connection, account, stamp)) {
        return false;
      }
      DailyReviveStore.setDailyTime(connection, "account", account, stamp.format(FMT));
      tx.commit();
      return true;
    } catch (SQLException ex) {
      throw new IllegalStateException("Daily account grant rolled back", ex);
    }
  }

  public static long onLogin(
      GameContext ctx,
      Session session,
      FeatureService service,
      FeatureDb db,
      long owner,
      long role) {
    return onLogin(ctx, session, service, db, owner, role, Clock.system(ZONE), true);
  }

  public static long onLogin(
      GameContext ctx,
      Session session,
      FeatureService service,
      FeatureDb db,
      long owner,
      long role,
      Clock clock,
      boolean pushAchievement) {
    Clock effectiveClock = clock == null ? Clock.system(ZONE) : clock;
    Instant instant = effectiveClock.instant();
    LocalDateTime stamp = LocalDateTime.ofInstant(instant, ZONE);
    try {
      long account = owner > 0 ? owner : db.accountIdOf(role);
      if (account > 0) {
        accountLevel(service, db, account, stamp);
      }
    } catch (RuntimeException ex) {
      log.warn("[daily] account grant failed", ex);
    }
    if (role <= 0) {
      return 0;
    }

    long revived = db.dailyRevival(role, stamp);
    ensurePeriodicMissionsOnLogin(ctx, role, instant);
    if (pushAchievement && ctx != null && session != null) {
      try {
        DailyMissionSync.pushAchievement(ctx, session, role, effectiveClock);
      } catch (Exception ex) {
        log.warn("[daily] login achievement push failed role={}", role, ex);
      }
    }
    return revived;
  }

  private static void ensurePeriodicMissionsOnLogin(GameContext ctx, long role, Instant instant) {
    if (ctx == null || ctx.database() == null || !ctx.database().solo().enabled()) {
      return;
    }
    try {
      DailyMissionService missions = DailyMissionSync.forStageSettlement(ctx);
      if (missions == null) {
        return;
      }
      try (Connection connection = ctx.database().open();
          WriteTxn txn = new WriteTxn(connection)) {
        missions.ensurePeriodicActive(connection, role, instant);
        txn.commit();
      }
    } catch (Exception ex) {
      log.warn("[daily] periodic mission warmup failed role={}", role, ex);
    }
  }

  static DailyMissionService.Claimed grantReward(
      Connection connection, long owner, String xpKey, DailyMissionRules.Reward reward)
      throws Exception {
    var grants = new ArrayList<FeatureDb.InventoryChange>();
    for (var entry : reward.items().entrySet()) {
      grants.addAll(RewardInventory.give(connection, owner, entry.getKey(), entry.getValue()));
    }
    long gold = wallet(connection, owner, reward.gold());
    CharacterProgressionDao.Change xp =
        reward.xp() == 0
            ? null
            : CharacterProgressionDao.grant(connection, owner, xpKey, reward.xp(), "DAILY_TODO");
    return new DailyMissionService.Claimed(true, gold, xp, List.copyOf(grants));
  }

  static long wallet(Connection connection, long owner, int gain) throws SQLException {
    try (var update =
        connection.prepareStatement(
            "UPDATE game_character SET gold=gold+? WHERE id=? AND delete_at IS NULL"
                + " AND gold BETWEEN 0 AND ? RETURNING gold")) {
      update.setInt(1, gain);
      update.setLong(2, owner);
      update.setInt(3, Integer.MAX_VALUE - gain);
      try (var row = update.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("Wallet cannot accept daily reward");
        }
        return row.getLong(1);
      }
    }
  }

  static void insertClaimed(
      Connection connection, long owner, String mission, String period, long epoch, int points)
      throws SQLException {
    String sql =
        "INSERT INTO p4_daily_mission(owner,mission,period,accepted_at,claimed_at,points)"
            + " VALUES(?,?,?,?,?,?) ON CONFLICT(owner,mission,period) DO NOTHING";
    if (DailyMissionService.change(connection, sql, owner, mission, period, epoch, epoch, points)
        != 1) {
      throw new SQLException("Daily reward receipt already exists");
    }
  }

  static int[] rawPoints(Connection connection, long owner, LocalDate day) throws SQLException {
    String sql =
        "SELECT coalesce(sum(CASE WHEN claimed_at>=? AND claimed_at<? THEN points ELSE 0 END),0),"
            + " coalesce(sum(points),0) FROM p4_daily_mission"
            + " WHERE owner=? AND claimed_at>=? AND claimed_at<?";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, dayStartEpochSecond(day));
      statement.setLong(2, nextDayStartEpochSecond(day));
      statement.setLong(3, owner);
      statement.setLong(4, weekStartEpochSecond(day));
      statement.setLong(5, nextWeekStartEpochSecond(day));
      try (var row = statement.executeQuery()) {
        row.next();
        return new int[] {row.getInt(1), row.getInt(2)};
      }
    }
  }

  static int countPrefix(Connection connection, long owner, String prefix, String period)
      throws SQLException {
    String sql =
        "SELECT count(*) FROM p4_daily_mission"
            + " WHERE owner=? AND period=? AND claimed_at IS NOT NULL AND mission LIKE ?";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setString(2, period);
      statement.setString(3, prefix + "%");
      try (var row = statement.executeQuery()) {
        return row.next() ? row.getInt(1) : 0;
      }
    }
  }
}
