// 【模块职责】在委派 StageSettlementSync.claim 前执行存活态校验，阻断死亡态翻牌并下发统一拒绝提示。
// 【上游入口与下游输出】CombatActionRouter.onStageReward 经本守卫委派 StageSettlementSync.claim；死亡态发送 3695 系统提示包。
// 【线程模型与不变量】无锁原子计数，线程安全；任何死亡态翻牌请求绝不触发 StageSettlementSync.claim 与奖励落库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 org.jfzr.expansion.L008DeadStateGateTest_PR1008 验证死亡态拦截与存活态放行。

package org.jfzr.expansion.l008;

import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Dead-state guard fronting {@link StageSettlementSync#claim(Session, byte[])}. */
public final class L008SettlementClaimGuard_PR1008 {
  public static final int OP_SYSTEM_NOTICE = 3695;
  public static final String DEAD_CLAIM_NOTICE = "角色已阵亡，请先复活后再领取通关翻牌奖励";
  private static final Logger log = LoggerFactory.getLogger(L008SettlementClaimGuard_PR1008.class);
  private static final AtomicLong REJECTED_DEAD_CLAIM_COUNT = new AtomicLong(0L);

  private L008SettlementClaimGuard_PR1008() {}

  /**
   * Delegates to {@link StageSettlementSync#claim(Session, byte[])} only when the session is alive.
   * When dead, rejects the claim, increments the audit counter, and emits a unified notice packet
   * when {@code context} is provided.
   */
  public static boolean claim(
      GameContext context, StageSettlementSync settlementSync, Session session, byte[] payload) {
    if (settlementSync == null || session == null) {
      return false;
    }
    if (!L008AliveStateGate_PR1008.isSessionAlive(session)) {
      long count = REJECTED_DEAD_CLAIM_COUNT.incrementAndGet();
      log.warn(
          "[l008] Rejected stage settlement claim while dead character={} run={} totalRejected={}",
          session.characterId(),
          session.dungeonRunId(),
          count);
      if (context != null) {
        context.sendPacket(
            session, new Packet(OP_SYSTEM_NOTICE, RoleListBuilder.wstr(DEAD_CLAIM_NOTICE)));
      }
      return false;
    }
    settlementSync.claim(session, payload);
    return true;
  }

  /** Overload for callers without a {@link GameContext} reference. */
  public static boolean claim(StageSettlementSync settlementSync, Session session, byte[] payload) {
    return claim(null, settlementSync, session, payload);
  }

  public static long rejectedDeadClaimCount() {
    return REJECTED_DEAD_CLAIM_COUNT.get();
  }

  public static void resetMetrics() {
    REJECTED_DEAD_CLAIM_COUNT.set(0L);
  }
}
