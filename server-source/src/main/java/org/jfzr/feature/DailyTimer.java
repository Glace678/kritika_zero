// 【模块职责】按固定业务时区调度服务端日切通知。
// 【上游入口与下游输出】FeatureHandler 启动，定时触发在线会话的日常刷新。
// 【线程模型与不变量】单守护调度线程有显式关闭句柄；游戏消息仍依会话发布路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】改日切须覆盖临界时间与停止定时，不让通知变成重复发放。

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

  private DailyTimer() {}

  static Runnable start(GameContext context, FeatureHandler features) {
    return schedule(() -> fire(context, features));
  }

  static Runnable schedule(Runnable fire) {
    ScheduledExecutorService timer =
        Executors.newSingleThreadScheduledExecutor(
            task -> {
              Thread thread = new Thread(task, "daily-timer");
              thread.setDaemon(true);
              return thread;
            });
    try {
      timer.scheduleAtFixedRate(
          fire, delayToNextCut(), TimeUnit.DAYS.toSeconds(1), TimeUnit.SECONDS);
      return timer::shutdownNow;
    } catch (RuntimeException ex) {
      timer.shutdownNow();
      throw ex;
    }
  }

  static long delayToNextCut() {
    return delayToNextCut(ZonedDateTime.now(ZONE));
  }

  static long delayToNextCut(ZonedDateTime zonedDateTime) {
    ZonedDateTime currentZonedDateTime =
        zonedDateTime.toLocalDate().atTime(LocalTime.of(6, 0)).atZone(ZONE);
    if (!currentZonedDateTime.isAfter(zonedDateTime)) {
      currentZonedDateTime = currentZonedDateTime.plusDays(1L);
    }

    long nanos = Duration.between(zonedDateTime, currentZonedDateTime).toNanos();
    return Math.max(1L, Math.ceilDiv(nanos, TimeUnit.SECONDS.toNanos(1)));
  }

  private static void fire(GameContext gameContext, FeatureHandler featureHandler) {
    try {
      int number = 0;

      for (Session clientSession : gameContext.sessions().all()) {
        if (refreshSession(gameContext, featureHandler, clientSession)) {
          number++;
        }
      }

      log.info(
          "[daily] \u26056 \u70b9\u5b9a\u65f6\u8865\u53d1\u5b8c\u6210\uff1a\u5728\u7ebf\u4f1a\u8bdd {} \u4e2a",
          number);
    } catch (Throwable failure) {
      log.warn("[daily] \u5b9a\u65f6\u8865\u53d1\u5931\u8d25: {}", failure.toString());
    }
  }

  private static boolean refreshSession(
      GameContext context, FeatureHandler features, Session session) {
    if (session == null || !session.channel().isActive()) {
      return false;
    }
    long role = session.characterId();
    if (role <= 0) {
      return false;
    }
    DailyGrants.onLogin(context, session, features.service(), features.db(), session.accountId(), role);
    GoldSender.sendField(context, session, 7, features.db().reviveStone(role));
    GoldSender.sendField(context, session, 6, features.db().reviveDaily(role));
    return true;
  }
}
