// 【模块职责】在通关翻牌领取 StageSettlementSync.claim 前执行死亡态拦截并下发统一拒绝提示。
// 【上游入口与下游输出】由 CombatActionRouter.onStageReward 路由切入；存活时委派 StageSettlementSync.claim，死亡时经 GameContext 发送 3695 提示包。
// 【线程模型与不变量】无锁原子计数，线程安全；死亡角色绝不触发 StageSettlementSync.claim 及任何奖励/背包变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 MonsterLootSync.pickup 一致的死亡态拒绝语义；修改后运行 L008DeadStateGateTest。

package org.jfzr.expansion.l008;

import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Dead-state guard wrapping StageSettlementSync.claim to block dead players from claiming cards. */
public final class L008SettlementClaimGuard {
  private static final Logger log = LoggerFactory.getLogger(L008SettlementClaimGuard.class);

  public static final int NOTICE_OPCODE = 3695;
  public static final String DEAD_CLAIM_NOTICE = "角色已阵亡，请复活后再领取通关翻牌奖励";

  private static final AtomicLong DEAD_CLAIM_REJECTED = new AtomicLong();

  private L008SettlementClaimGuard() {}

  /**
   * Validates that the session is alive before delegating to StageSettlementSync.claim. Returns
   * true if delegated, or false if rejected due to invalid arguments or dead state.
   */
  public static boolean claim(
      GameContext ctx, StageSettlementSync settlementSync, Session session, byte[] payload) {
    if (settlementSync == null || !checkAliveOrReject(ctx, session)) {
      return false;
    }
    settlementSync.claim(session, payload);
    return true;
  }

  /** Convenience overload for callers without a GameContext reference. */
  public static boolean claim(StageSettlementSync settlementSync, Session session, byte[] payload) {
    return claim(null, settlementSync, session, payload);
  }

  /**
   * Checks whether the session is alive; if dead, increments rejection count, logs, and sends
   * notice opcode 3695 when GameContext is provided.
   */
  public static boolean checkAliveOrReject(GameContext ctx, Session session) {
    if (session == null) {
      return false;
    }
    if (!L008AliveStateGate.isSessionAlive(session)) {
      DEAD_CLAIM_REJECTED.incrementAndGet();
      log.warn(
          "[l008] Rejected dead-state settlement claim char={} run={}",
          session.characterId(),
          session.dungeonRunId());
      if (ctx != null) {
        ctx.sendPacket(session, new Packet(NOTICE_OPCODE, RoleListBuilder.wstr(DEAD_CLAIM_NOTICE)));
      }
      return false;
    }
    return true;
  }

  public static long deadClaimRejectedCount() {
    return DEAD_CLAIM_REJECTED.get();
  }

  public static void resetMetricsForTests() {
    DEAD_CLAIM_REJECTED.set(0L);
  }
}
