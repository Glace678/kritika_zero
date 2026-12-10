package org.jfzr.feature;

import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DailyTimer {
  private static final Logger log = LoggerFactory.getLogger(DailyTimer.class);
  private static final ZoneId ZONE = ZoneId.of("+8");

  private DailyTimer() {
  }

  static Runnable start(GameContext context, FeatureHandler features) {
    return schedule(() -> fire(context, features));
  }

  static Runnable schedule(Runnable fire) {
    ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
      Thread thread = new Thread(task, "daily-timer");
      thread.setDaemon(true);
      return thread;
    });
    try {
      timer.scheduleAtFixedRate(fire, delayToNextCut(), TimeUnit.DAYS.toSeconds(1), TimeUnit.SECONDS);
      return timer::shutdownNow;
    } catch (RuntimeException ex) {
      timer.shutdownNow();
      throw ex;
    }
  }

  static long delayToNextCut() {
    ZonedDateTime var0 = ZonedDateTime.now(ZONE);
    ZonedDateTime var1 = var0.toLocalDate().atTime(LocalTime.of(6, 0)).atZone(ZONE);
    if (!var1.isAfter(var0)) {
      var1 = var1.plusDays(1L);
    }

    return Math.max(1L, Duration.between(var0, var1).getSeconds());
  }

  private static void fire(GameContext var0, FeatureHandler var1) {
    try {
      int var2 = 0;

      for (Session var4 : var0.sessions().all()) {
        if (var4 != null && var4.channel().isActive()) {
          long var5 = (long)var4.characterId();
          if (var5 > 0L) {
            DailyGrants.onLogin(var0, var4, var1.service(), var1.db(), var4.accountId(), var5);
            GoldSender.sendField(var0, var4, 7, var1.db().reviveStone(var5));
            GoldSender.sendField(var0, var4, 6, var1.db().reviveDaily(var5));
            var2++;
          }
        }
      }

      log.info("[daily] \u26056 \u70b9\u5b9a\u65f6\u8865\u53d1\u5b8c\u6210\uff1a\u5728\u7ebf\u4f1a\u8bdd {} \u4e2a", var2);
    } catch (Throwable var7) {
      log.warn("[daily] \u5b9a\u65f6\u8865\u53d1\u5931\u8d25: {}", var7.toString());
    }
  }
}
