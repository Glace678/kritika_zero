// 【模块职责】按业务日计算登录发放和账号等级奖励。
// 【上游入口与下游输出】FeatureService 登录流驱动，以持久规则及账号状态确认是否应发。
// 【线程模型与不变量】同账号同业务日区分重复登录，不能以日历刷新代替事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改日切前测试跨时区、重复进入和实际到账。

package org.jfzr.feature;

import java.time.Instant;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DailyGrants {
  private static final Logger log = LoggerFactory.getLogger(DailyGrants.class);
  private static final ZoneId ZONE = ZoneId.of("+8");
  private static final LocalTime CUT = LocalTime.of(6, 0);
  private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  public static final int DAILY_REVIVE = 3;

  private DailyGrants() {}

  public static LocalDate businessDay() {
    return businessDay(now());
  }

  public static LocalDate businessDay(Instant instant) {
    return businessDay(instant.atZone(ZONE).toLocalDateTime());
  }

  static LocalDateTime now() {
    return ZonedDateTime.now(ZONE).toLocalDateTime();
  }

  static LocalDate businessDay(LocalDateTime stamp) {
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
    LocalDateTime stamp = now();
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

    return db.dailyRevival(role, stamp);
  }
}
