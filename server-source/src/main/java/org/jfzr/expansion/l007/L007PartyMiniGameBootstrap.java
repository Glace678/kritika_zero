// 【模块职责】组队小游戏生产装配器：幂等注册 5 项生命周期与同步钩子并提供优雅停机。
// 【上游入口与下游输出】服务端启动流程调用 install(ctx, dao)；装配 PartyMiniGameService 清理、调度、钱包/在线检查与 0x76AE 推送。
// 【线程模型与不变量】安装与停机由 LIFECYCLE_LOCK 串行保护，重复 install 严格幂等不重复创建定时线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整钩子顺序或推送协议后运行 L007PartyMiniGameLifecycleTest。
package org.jfzr.expansion.l007;

import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L007PartyMiniGameBootstrap {
  private static final Logger log = LoggerFactory.getLogger(L007PartyMiniGameBootstrap.class);
  public static final long DEFAULT_TIMEOUT_POLL_MS = 1000L;

  private static final Object LIFECYCLE_LOCK = new Object();
  private static volatile boolean installed;
  private static volatile int lastCleanedStaleMatches;

  private L007PartyMiniGameBootstrap() {}

  public record InstallReport(
      boolean newlyInstalled,
      int staleMatchesCleaned,
      long timeoutPollIntervalMs) {
    static InstallReport alreadyInstalled(long intervalMs) {
      return new InstallReport(false, 0, intervalMs);
    }
  }

  public static InstallReport install(GameContext ctx, P12WaveStateDao dao) {
    return install(ctx, dao, DEFAULT_TIMEOUT_POLL_MS, System.currentTimeMillis(), false);
  }

  public static InstallReport install(
      GameContext ctx, P12WaveStateDao dao, long timeoutPollIntervalMs, long nowMillis) {
    return install(ctx, dao, timeoutPollIntervalMs, nowMillis, false);
  }

  public static InstallReport install(
      GameContext ctx,
      P12WaveStateDao dao,
      long timeoutPollIntervalMs,
      long nowMillis,
      boolean enableTileRewardPushHook) {
    if (ctx == null || dao == null) {
      throw new IllegalArgumentException("GameContext and P12WaveStateDao must not be null");
    }
    long safeInterval = Math.max(250L, timeoutPollIntervalMs);
    synchronized (LIFECYCLE_LOCK) {
      if (installed) {
        return InstallReport.alreadyInstalled(safeInterval);
      }
      L007EscapePenaltyLedger.ensureSchema(dao);
      L007EasterEggSettlementCommitter.ensureSchema(dao);
      int cleaned = PartyMiniGameService.cleanupStaleMatchesOnStartup(dao, nowMillis);
      PartyMiniGameService.bindSessionWalletSync(ctx);
      PartyMiniGameService.bindOnlineSessionChecker(ctx);
      if (enableTileRewardPushHook) {
        PartyMiniGameService.setTileRewardPushHook(
            (matchId, characterId, grant, packet) ->
                deliverTileReward(ctx, matchId, characterId, grant, packet));
      } else {
        PartyMiniGameService.setTileRewardPushHook(null);
      }
      PartyMiniGameService.startTimeoutScheduler(dao, safeInterval);
      lastCleanedStaleMatches = cleaned;
      installed = true;
      log.info(
          "[L007-minigame] bootstrap installed: staleCleaned={} pollMs={} tilePushHook={}",
          cleaned,
          safeInterval,
          enableTileRewardPushHook);
      return new InstallReport(true, cleaned, safeInterval);
    }
  }

  public static void shutdown() {
    synchronized (LIFECYCLE_LOCK) {
      PartyMiniGameService.stopTimeoutScheduler();
      PartyMiniGameService.bindSessionWalletSync(null);
      PartyMiniGameService.bindOnlineSessionChecker(null);
      PartyMiniGameService.setTileRewardPushHook(null);
      L007PartySyncLifecycleGuard.clearTrackedMatches();
      installed = false;
      log.info("[L007-minigame] bootstrap shutdown complete");
    }
  }

  public static boolean isInstalled() {
    return installed;
  }

  public static int lastCleanedStaleMatches() {
    return lastCleanedStaleMatches;
  }

  private static void deliverTileReward(
      GameContext ctx,
      long matchId,
      int characterId,
      PartyMiniGameService.TileRewardGrant grant,
      Packet packet) {
    Packet outgoing = packet != null ? packet : PartyMiniGameService.buildTileRewardPacket(grant);
    if (outgoing == null) {
      return;
    }
    if (PartyMiniGameBroadcaster.hasRoom(matchId)) {
      PartyMiniGameBroadcaster.broadcastToAll(matchId, outgoing);
    } else {
      Session target = findOnlineSession(ctx, characterId);
      if (target == null) {
        return;
      }
      ctx.sendPacket(target, outgoing);
    }
    log.debug(
        "[L007-minigame] pushed tile reward 0x76AE match={} char={} item={}",
        matchId,
        characterId,
        grant != null ? grant.itemId() : "");
  }

  private static Session findOnlineSession(GameContext ctx, int characterId) {
    if (ctx == null || ctx.sessions() == null || characterId <= 0) {
      return null;
    }
    for (Session session : ctx.sessions().all()) {
      if (session != null && !session.isRevoked() && session.characterId() == characterId) {
        return session;
      }
    }
    return null;
  }
}
