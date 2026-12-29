// 【模块职责】按固定业务时区调度服务端日切通知。
// 【上游入口与下游输出】FeatureHandler 启动，定时触发在线会话的日常刷新。
// 【线程模型与不变量】单守护调度线程有显式关闭句柄；游戏消息仍依会话发布路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】改日切须覆盖临界时间与停止定时，不让通知变成重复发放。

package org.jfzr.feature;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DailyTimer {
  private static final Logger log = LoggerFactory.getLogger(DailyTimer.class);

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
    return delayToNextCut(Instant.now());
  }

  static long delayToNextCut(Instant now) {
    long nextCut = DailyGrants.nextDayStartEpochSecond(DailyGrants.businessDay(now));
    return Math.max(1L, nextCut - now.getEpochSecond());
  }

  static long delayToNextWeeklyCut(Instant now) {
    long nextCut = DailyGrants.nextWeekStartEpochSecond(DailyGrants.businessDay(now));
    return Math.max(1L, nextCut - now.getEpochSecond());
  }

  private static void fire(GameContext gameContext, FeatureHandler featureHandler) {
    try {
      fire(gameContext, featureHandler, Instant.now());
    } catch (Throwable failure) {
      log.warn("[daily] \u5b9a\u65f6\u8865\u53d1\u5931\u8d25: {}", failure.toString());
    }
  }

  static int fire(GameContext gameContext, FeatureHandler featureHandler, Instant now) {
    boolean weeklyReset =
        DailyGrants.businessDay(now).getDayOfWeek() == DailyGrants.WEEKLY_RESET_DAY;
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    int succeeded = 0;
    int failed = 0;

    for (Session clientSession : gameContext.sessions().all()) {
      if (clientSession == null) {
        continue;
      }
      try {
        if (!clientSession.channel().isActive()) {
          continue;
        }
        long characterId = (long) clientSession.characterId();
        if (characterId <= 0L) {
          continue;
        }
        refreshSession(gameContext, featureHandler, clientSession, characterId, weeklyReset, clock);
        succeeded++;
      } catch (Throwable failure) {
        failed++;
        log.warn(
            "[daily] \u5355\u4f1a\u8bdd\u5b9a\u65f6\u5237\u65b0\u5931\u8d25 session={} character={}: {}",
            clientSession.id(),
            clientSession.characterId(),
            failure.toString());
      }
    }

    log.info(
        "[daily] \u26056 \u70b9\u5b9a\u65f6\u8865\u53d1\u5b8c\u6210\uff1a\u6210\u529f {} \u4e2a\uff0c\u5931\u8d25 {} \u4e2a\uff0c\u5468\u5207={}",
        succeeded,
        failed,
        weeklyReset);
    return succeeded;
  }

  private static void refreshSession(
      GameContext gameContext,
      FeatureHandler featureHandler,
      Session clientSession,
      long characterId,
      boolean weeklyReset,
      Clock clock)
      throws Exception {
    DailyGrants.onLogin(
        gameContext,
        clientSession,
        featureHandler.service(),
        featureHandler.db(),
        clientSession.accountId(),
        characterId);
    GoldSender.sendField(
        gameContext, clientSession, 7, featureHandler.db().reviveStone(characterId));
    GoldSender.sendField(
        gameContext, clientSession, 6, featureHandler.db().reviveDaily(characterId));
    DailyMissionSync.pushBoundaryReset(
        gameContext, clientSession, characterId, weeklyReset, clock);
  }
}
