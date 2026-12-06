package org.jfzr.feature;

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

  private DailyGrants() {
  }

  public static LocalDate businessDay() {
    ZonedDateTime var0 = ZonedDateTime.now(ZONE);
    LocalDate var1 = var0.toLocalDate();
    return var0.toLocalTime().isBefore(CUT) ? var1.minusDays(1L) : var1;
  }

  private static boolean alreadyDone(String var0) {
    if (var0 != null && !var0.isBlank()) {
      try {
        LocalDateTime var1 = FeaturePackets.parseExpire(var0);
        if (var1 == null) {
          return false;
        } else {
          LocalDate var2 = var1.toLocalTime().isBefore(CUT) ? var1.toLocalDate().minusDays(1L) : var1.toLocalDate();
          return var2.equals(businessDay());
        }
      } catch (RuntimeException var3) {
        return false;
      }
    } else {
      return false;
    }
  }

  public static void accountLevel(FeatureService var0, FeatureDb var1, long var2) {
    if (var2 > 0L && var0 != null && var1 != null) {
      try {
        if (!alreadyDone(var1.dailyTime("account", var2))) {
          var0.dailyVip(var2);
          var1.setDailyTime("account", var2, ZonedDateTime.now(ZONE).format(FMT));
          log.info("[daily] \u2605\u8d26\u53f7\u7ea7\u5df2\u5904\u7406(\u767b\u5f55\u671f) account={}", var2);
        }
      } catch (RuntimeException var5) {
        log.warn("[daily] \u8d26\u53f7\u7ea7(\u767b\u5f55\u671f)\u5904\u7406\u5931\u8d25: {}", var5.getMessage());
      }
    }
  }

  public static long onLogin(GameContext var0, Session var1, FeatureService var2, FeatureDb var3, long var4, long var6) {
    ZonedDateTime var8 = ZonedDateTime.now(ZONE);
    String var9 = var8.format(FMT);

    try {
      long var10 = var4 > 0L ? var4 : var3.accountIdOf(var6);
      if (var10 > 0L && !alreadyDone(var3.dailyTime("account", var10))) {
        var2.dailyVip(var10);
        var3.setDailyTime("account", var10, var9);
        log.info("[daily] \u2605\u8d26\u53f7\u7ea7\u5df2\u5904\u7406 account={}\uff08{}\uff09", var10, var9);
      }
    } catch (RuntimeException var14) {
      log.warn("[daily] \u8d26\u53f7\u7ea7\u5904\u7406\u5931\u8d25: {}", var14.getMessage());
    }

    long var15 = 0L;

    try {
      if (var6 > 0L) {
        if (!alreadyDone(var3.dailyTime("game_character", var6))) {
          var3.setDailyRevive(var6, 3, businessDay().toString());
          var15 = 3L;
          var3.setDailyTime("game_character", var6, var9);
          log.info("[daily] \u2605\u89d2\u8272\u7ea7\u5df2\u53d1\u653e\u6bcf\u65e5\u590d\u6d3b\u77f3 {}\uff08char={}\uff09", var15, var6);
        } else {
          var15 = var3.reviveDaily(var6);
        }
      }
    } catch (RuntimeException var13) {
      log.warn("[daily] \u89d2\u8272\u7ea7\u5904\u7406\u5931\u8d25: {}", var13.getMessage());
    }

    return var15;
  }
}
