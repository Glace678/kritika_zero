// 【模块职责】适配 c76e293b7 跨场景链路，提供对齐 executeCrossStageLink 布尔契约的所有权校验与解绑锁互斥防线胶囊。
// 【上游入口与下游输出】供 CrossStageTransfer.useCrossStageLink 单行接线调用；委托 L090_CrossStageGuard 并保护落库与状态应用原子性。
// 【线程模型与不变量】入口无锁快拒后获取 session.detachLock() 与 SessionGatewayRouter.detachCharacterRuntime 互斥，返回 false 时由调用方 finally 释放 ENTRY_IN_PROGRESS。
// 【安全修改指南】修改门控条件或降级开关后，必须运行 org.jfzr.redteam.race.L090_CrossStageWarpGateRaceTest 验证 32 线程顶号与协议帧序回归。
package org.jfzr.redteam.guards;

import java.util.function.BooleanSupplier;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

public final class L090_CrossStageOwnerLockGuard {
  public static final String GUARD_ENABLED_PROP = L090_CrossStageGuard.GUARD_ENABLED_PROP;

  private L090_CrossStageOwnerLockGuard() {}

  public static boolean isGuardEnabled() {
    return L090_CrossStageGuard.isGuardEnabled();
  }

  public static boolean isEligibleActiveOwner(SessionManager sessions, Session session) {
    return sessions != null
        && session != null
        && !session.isRevoked()
        && session.characterId() > 0
        && isChannelActive(session)
        && sessions.isActiveAccountOwner(session);
  }

  public static boolean executeGuardedTransition(
      SessionManager sessions, Session session, BooleanSupplier transitionAction) {
    if (transitionAction == null) {
      return false;
    }
    if (!isGuardEnabled()) {
      return transitionAction.getAsBoolean();
    }
    if (!isEligibleActiveOwner(sessions, session)) {
      return false;
    }
    boolean[] entered = new boolean[1];
    boolean allowed = L090_CrossStageGuard.executeGuardedWarp(
        sessions,
        session,
        () -> {
          if (isChannelActive(session)) {
            entered[0] = transitionAction.getAsBoolean();
          }
        });
    return allowed && entered[0];
  }

  private static boolean isChannelActive(Session session) {
    return session != null && session.channel() != null && session.channel().isActive();
  }
}
