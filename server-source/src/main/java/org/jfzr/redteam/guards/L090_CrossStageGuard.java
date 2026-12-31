// 【模块职责】为跨场景传送提供三段撤销态、活跃账号所有权与解绑锁互斥防线胶囊，阻断被踢旧会话覆写存档与残留幽灵房间。
// 【上游入口与下游输出】供 CrossStageTransfer.useCrossStageLink 调用；通过 SessionManager 与 Session.detachLock 门控后执行传入的落库与状态应用回调。
// 【线程模型与不变量】无锁入口快拒后获取 session.detachLock() 与 SessionGatewayRouter.detachCharacterRuntime 严格互斥，锁内复核撤销态、所有权与角色绑定。
// 【安全修改指南】修改门控条件或降级开关后，必须运行 org.jfzr.redteam.race.L090_CrossStageTransferRaceTest 与 CrossStageTransferBoundaryRegression。
package org.jfzr.redteam.guards;

import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

public final class L090_CrossStageGuard {
  public static final String GUARD_ENABLED_PROP = "jfzr.l090.crossStageGuard";

  private L090_CrossStageGuard() {}

  public static boolean isGuardEnabled() {
    String raw = System.getProperty(GUARD_ENABLED_PROP);
    return raw == null || !"false".equalsIgnoreCase(raw.trim());
  }

  public static boolean executeGuardedWarp(
      SessionManager sessions, Session session, Runnable persistAndApplyAction) {
    if (persistAndApplyAction == null) {
      return false;
    }
    if (!isGuardEnabled()) {
      persistAndApplyAction.run();
      return true;
    }
    if (!isEligibleActiveOwner(sessions, session)) {
      return false;
    }
    synchronized (session.detachLock()) {
      if (!isEligibleActiveOwner(sessions, session)) {
        return false;
      }
      persistAndApplyAction.run();
      return true;
    }
  }

  private static boolean isEligibleActiveOwner(SessionManager sessions, Session session) {
    return sessions != null
        && session != null
        && !session.isRevoked()
        && session.characterId() > 0
        && sessions.isActiveAccountOwner(session);
  }
}
