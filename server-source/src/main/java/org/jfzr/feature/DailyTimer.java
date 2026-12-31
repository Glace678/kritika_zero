// 【模块职责】按固定业务时区调度服务端日切通知。
// 【上游入口与下游输出】FeatureHandler 启动，定时触发在线会话的日常刷新。
// 【线程模型与不变量】单守护调度线程有显式关闭句柄；游戏消息仍依会话发布路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】改日切须覆盖临界时间与停止定时，不让通知变成重复发放。

package org.jfzr.feature;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.WeekFields;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DailyTimer {
  private static final Logger log = LoggerFactory.getLogger(DailyTimer.class);
  static final long TITLE_EXPIRY_SWEEP_INTERVAL_SECONDS = 60L;
  public static final String RANKING_ARCHIVE_PROP = "jfzr.ranking.autoArchive";

  private DailyTimer() {}

  static Runnable start(GameContext context, FeatureHandler features) {
    return schedule(() -> fire(context, features), () -> sweepExpiredTitles(context));
  }

  static Runnable schedule(Runnable fire) {
    return schedule(fire, null);
  }

  static Runnable schedule(Runnable fire, Runnable titleSweep) {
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
      if (titleSweep != null) {
        timer.scheduleWithFixedDelay(
            titleSweep,
            TITLE_EXPIRY_SWEEP_INTERVAL_SECONDS,
            TITLE_EXPIRY_SWEEP_INTERVAL_SECONDS,
            TimeUnit.SECONDS);
      }
      return timer::shutdownNow;
    } catch (RuntimeException ex) {
      timer.shutdownNow();
      throw ex;
    }
  }

  static long delayToNextCut() {
    return delayToNextCut(Instant.now());
  }

  static long delayToNextCut(java.time.ZonedDateTime now) {
    return delayToNextCut(now.toInstant());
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

    if (weeklyReset && gameContext != null && gameContext.database() != null) {
      archiveSeasonForBusinessDay(
          gameContext.database(), DailyGrants.businessDay(now).minusDays(1));
    }

    log.info(
        "[daily] \u26056 \u70b9\u5b9a\u65f6\u8865\u53d1\u5b8c\u6210\uff1a\u6210\u529f {} \u4e2a\uff0c\u5931\u8d25 {} \u4e2a\uff0c\u5468\u5207={}",
        succeeded,
        failed,
        weeklyReset);
    return succeeded;
  }

  public static int archiveSeasonForBusinessDay(Database db, LocalDate completedBusinessDay) {
    if (!Boolean.parseBoolean(System.getProperty(RANKING_ARCHIVE_PROP, "true"))
        || db == null
        || completedBusinessDay == null) {
      return 0;
    }
    WeekFields iso = WeekFields.ISO;
    int weekYear = completedBusinessDay.get(iso.weekBasedYear());
    int weekNumber = completedBusinessDay.get(iso.weekOfWeekBasedYear());
    String seasonKey = String.format("%04d-W%02d", weekYear, weekNumber);
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      int archived = RankingPersistenceService.archiveCurrentSeason(dao, seasonKey);
      log.info("[daily] ranking season archived season={} rows={}", seasonKey, archived);
      return archived;
    } catch (RuntimeException failure) {
      log.warn("[daily] ranking season archive failed season={}: {}", seasonKey, failure.getMessage());
      return 0;
    }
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

  private static void sweepExpiredTitles(GameContext gameContext) {
    try {
      sweepExpiredTitles(gameContext, Instant.now());
    } catch (Throwable failure) {
      log.warn("[daily] 过期称号巡检失败: {}", failure.toString());
    }
  }

  static int sweepExpiredTitles(GameContext gameContext, Instant now) {
    if (gameContext == null || !gameContext.database().solo().enabled()) {
      return 0;
    }
    long nowEpochSec = (now == null ? Instant.now() : now).getEpochSecond();
    int refreshed = 0;
    for (Session clientSession : gameContext.sessions().all()) {
      if (clientSession == null) {
        continue;
      }
      try {
        if (sweepSessionTitle(gameContext, clientSession, nowEpochSec)) {
          refreshed++;
        }
      } catch (Throwable failure) {
        log.warn(
            "[daily] 单会话过期称号巡检失败 session={} character={}: {}",
            clientSession.id(),
            clientSession.characterId(),
            failure.toString());
      }
    }
    return refreshed;
  }

  private static boolean sweepSessionTitle(
      GameContext gameContext, Session clientSession, long nowEpochSec) {
    if (clientSession.channel() == null || !clientSession.channel().isActive()) {
      return false;
    }
    long characterId = clientSession.characterId();
    if (characterId <= 0L) {
      return false;
    }
    var expired =
        TitleSelection.pruneExpiredAt(gameContext.database(), characterId, nowEpochSec);
    if (expired.isEmpty()) {
      return false;
    }
    TitleSelectionSync.publishSelectedAndStatus(gameContext, clientSession, nowEpochSec);
    log.info(
        "[daily] 在线角色过期称号已卸载 session={} character={} expired={}",
        clientSession.id(),
        characterId,
        expired);
    return true;
  }
}
