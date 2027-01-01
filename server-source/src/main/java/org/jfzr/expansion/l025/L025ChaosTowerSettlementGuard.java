// 【模块职责】提供混沌之塔 0x3BBF 普通关卡二次结算互斥守卫与终层 20 层排行榜原子入榜适配。
// 【上游入口与下游输出】供 StageClearRewards.hasClearAuthority 与 TowerSettlement.prepare 最小挂载，写入委派至 L025ChaosTowerRankService。
// 【线程模型与不变量】无共享可变状态、全静态方法；难度校验严格 fail-closed（仅接受 {4, 109, 1009}），入榜非致命异常不破坏已提交的翻牌事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更守卫规则或入榜参数后运行 L025ChaosTowerSettlementGuardTest 与 L025ChaosTowerRankServiceTest。

package org.jfzr.expansion.l025;

import org.jfzr.balance.RunMetrics;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 混沌之塔结算互斥守卫与终层排行榜写入适配器。
 *
 * <p>1) 在 {@code 0x3BBF} 普通关卡结算入口阻断 {@link ChaosTower#ID} 模式，防止客户端在 20 层结算后
 * 补发 {@code 0x3BBF} 触发二次发奖或将层数错算为 {@code 4}/{@code 10}；
 * 2) 在 {@code TowerSettlement.prepare} 提交翻牌单据后，将真实 20 层优胜成绩经
 * {@link L025ChaosTowerRankService#recordClearFromCharacterAtomic} 原子登记到分难度榜单。
 */
public final class L025ChaosTowerSettlementGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L025ChaosTowerSettlementGuard.class);

  private L025ChaosTowerSettlementGuard() {}

  /** 判断给定关卡 ID 是否为混沌之塔模式（去空白、大小写无关精确匹配 {@link ChaosTower#ID}）。 */
  public static boolean isChaosTowerStage(String stageId) {
    if (stageId == null) {
      return false;
    }
    String normalized = stageId.trim();
    return !normalized.isEmpty() && ChaosTower.ID.equalsIgnoreCase(normalized);
  }

  /**
   * 校验当前 {@code 0x3BBF} 普通关卡结算包是否允许进入普通结算通道。
   *
   * <p>若请求关卡或会话当前关卡属于混沌之塔模式，返回 {@code false} 并记录告警日志；
   * 对普通副本、竞技场、怪物波次与空会话返回 {@code true}（不替代 {@code bossSector && settlementDone && hasRunId} 校验）。
   */
  public static boolean allowStageClearPacket(Session session, String stageId) {
    boolean requestIsTower = isChaosTowerStage(stageId);
    String sessionStage = session == null ? null : session.currentStage();
    boolean sessionIsTower = isChaosTowerStage(sessionStage);
    if (requestIsTower || sessionIsTower) {
      log.warn(
          "[l025-chaos-guard] 拦截 0x3BBF 混沌之塔二次结算请求 char={} requestStage={} sessionStage={}",
          session == null ? -1 : session.characterId(),
          stageId,
          sessionStage);
      return false;
    }
    return true;
  }

  /**
   * 解析合法的混沌之塔排行榜难度档位（仅允许 {@code {4, 109, 1009}}）。
   * 优先使用 {@code difficultyTier}，其次回退检查 {@code session.dungeonDifficulty()}；若仍非法则返回 {@code -1}（fail-closed）。
   */
  public static int resolveRankDifficulty(int difficultyTier, Session session) {
    if (L025ChaosTowerRankService.isValidDifficulty(difficultyTier)) {
      return difficultyTier;
    }
    if (session != null && L025ChaosTowerRankService.isValidDifficulty(session.dungeonDifficulty())) {
      return session.dungeonDifficulty();
    }
    return -1;
  }

  /**
   * 在 {@code TowerSettlement.prepare} 成功提交翻牌事务后，将混沌之塔第 20 层真实通关成绩写入分难度排行榜。
   *
   * <p>严格校验混沌之塔会话态、角色 ID、合法难度 {@code {4, 109, 1009}} 与耗时边界（{@code >= 1000ms}），
   * 并捕获所有非致命运行时异常，确保不破坏已提交的翻牌单据与进度解锁。
   *
   * @return 若本次通关刷新并写入了排行榜记录返回 {@code true}，否则返回 {@code false}
   */
  public static boolean recordTowerTerminalClear(
      Database db,
      P12WaveStateDao dao,
      Session session,
      int difficultyTier,
      int level,
      long elapsedMs,
      RunMetrics.Snapshot metrics) {
    if (session == null) {
      log.warn("[l025-chaos-guard] 忽略终层入榜：session 为空");
      return false;
    }
    if (!ChaosTower.ID.equals(session.currentStage())) {
      log.warn(
          "[l025-chaos-guard] 忽略终层入榜：非混沌之塔会话 char={} stage={}",
          session.characterId(),
          session.currentStage());
      return false;
    }
    int charId = session.characterId();
    if (charId <= 0) {
      log.warn("[l025-chaos-guard] 忽略终层入榜：非法角色 ID={}", charId);
      return false;
    }
    int resolvedDifficulty = resolveRankDifficulty(difficultyTier, session);
    if (resolvedDifficulty < 0) {
      log.warn(
          "[l025-chaos-guard] 拒绝终层入榜：非法难度档位 char={} difficultyTier={} sessionDifficulty={}",
          charId,
          difficultyTier,
          session.dungeonDifficulty());
      return false;
    }
    if (elapsedMs < L025ChaosTowerRankService.MIN_VALID_CLEAR_TIME_MS
        || elapsedMs > L025ChaosTowerRankService.MAX_CLEAR_TIME_MS) {
      log.warn(
          "[l025-chaos-guard] 拒绝终层入榜：异常通关耗时 char={} difficulty={} elapsedMs={}",
          charId,
          resolvedDifficulty,
          elapsedMs);
      return false;
    }
    P12WaveStateDao effectiveDao = dao != null ? dao : (db != null ? new P12WaveStateDao(db) : null);
    if (effectiveDao == null) {
      log.warn("[l025-chaos-guard] 忽略终层入榜：db 与 dao 均为空 char={}", charId);
      return false;
    }

    long rawScore = metrics == null ? 0L : Math.max(0L, metrics.score());
    int scorePoint = (int) Math.min(StageRankingStore.MAX_SCORE_POINT, rawScore);
    long dps =
        rawScore > 0L
            ? Math.min(StageRankingStore.MAX_DPS, (rawScore * 1000L) / elapsedMs)
            : 0L;
    int fallbackLevel = Math.max(1, level);

    try {
      return L025ChaosTowerRankService.recordClearFromCharacterAtomic(
          effectiveDao,
          resolvedDifficulty,
          charId,
          fallbackLevel,
          L025ChaosTowerRankService.MAX_CLEAR_FLOOR,
          scorePoint,
          elapsedMs,
          dps);
    } catch (RuntimeException failure) {
      log.warn(
          "[l025-chaos-guard] 终层排行榜写入异常（已隔离，不影响已提交翻牌结算）char={} difficulty={}",
          charId,
          resolvedDifficulty,
          failure);
      return false;
    }
  }
}
