// 【模块职责】为 OP_LOCAL_DEAD (3165) 提供权威判死与 state.dead 幂等门控，阻断 -1.0 存活哨兵绕过与重复重放。
// 【上游入口与下游输出】供 P12CombatReports.handleStageUplink(OP_LOCAL_DEAD) 单行调用，只读检查 Session 与 ActorReportState。
// 【线程模型与不变量】无状态纯函数，线程安全；仅当非城镇、combatPlayerHp == 0.0 且 !state.dead 时放行，其余一律 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改门控条件后执行 python3 server-source/build.py 并运行 L060_LocalDeadGateGuardTest。
package org.jfzr.redteam.guards;

import org.jfzr.feature.P12CombatReports;
import org.jfzr.session.Session;

/**
 * L060 零冲突防御胶囊：收口 {@code OP_LOCAL_DEAD (3165)} 死亡门控。
 *
 * <p>对齐 {@code P12CombatReports.isAuthoritativelyDead(Session)} 契约（{@code combatPlayerHp() == 0.0}），
 * 拦截副本入场存活哨兵 {@code -1.0}、正血量、{@code NaN}/非有限值、城镇态与 {@code state.dead == true}
 * 的重复重放，阻断存活期自净化非全局减益及 {@code SpecialAttackStateService.resetActiveSession} SQLite 写锁放大。
 */
public final class L060_LocalDeadGateGuard {
  private L060_LocalDeadGateGuard() {}

  /**
   * 判定当前会话是否允许执行 {@code OP_LOCAL_DEAD (3165)} 死亡结算。
   *
   * @param session 客户端会话（null 或城镇态一律拒绝）
   * @param state 战斗上报状态（null 或已标记 {@code dead == true} 一律拒绝）
   * @return 仅当非城镇、权威血量精确等于 {@code 0.0} 且尚未死亡时返回 {@code true}
   */
  public static boolean allowLocalDead(
      Session session, P12CombatReports.ActorReportState state) {
    if (session == null || state == null) {
      return false;
    }
    if (session.villageEntry() || state.dead) {
      return false;
    }
    return session.combatPlayerHp() == 0.0;
  }
}
