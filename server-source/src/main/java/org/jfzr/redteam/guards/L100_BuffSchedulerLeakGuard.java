// 【模块职责】提供 BuffTickScheduler 角色反注册零冲突防御胶囊，防止断线/死亡后 actorHps 与关联状态泄漏。
// 【上游入口与下游输出】接收外部传入的 BuffTickScheduler 与 Session 或 actorSerial；校验有效后委托 BuffTickScheduler.removeActor 清理。
// 【线程模型与不变量】无状态静态工具类，线程安全依赖 BuffTickScheduler.removeActor 的同步语义；null 或非正 actorSerial 安全无操作。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L100_BuffSchedulerLeakGuardTest 与 LongRunHeapThreadFdLeakSoakTest 回归验证。
package org.jfzr.redteam.guards;

import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.session.Session;

/**
 * 零冲突防御胶囊：在玩家会话断线或角色退出时统一反注册 {@link BuffTickScheduler} 中的
 * {@code actorBuffs}、{@code actorHps} 与 {@code floors} 条目。
 */
public final class L100_BuffSchedulerLeakGuard {
  private L100_BuffSchedulerLeakGuard() {}

  /**
   * 按角色序号从调度器移除其 Buff、HP 与地面效果状态。
   *
   * @param scheduler 目标增益调度器，可为 {@code null}
   * @param actorSerial 角色实体序号，仅 {@code > 0} 时执行移除
   * @return 实际触发 {@link BuffTickScheduler#removeActor(int)} 时返回 {@code true}，否则返回 {@code false}
   */
  public static boolean evictActor(BuffTickScheduler scheduler, int actorSerial) {
    if (scheduler == null || actorSerial <= 0) {
      return false;
    }
    scheduler.removeActor(actorSerial);
    return true;
  }

  /**
   * 在会话解绑/断线时提取 {@link Session#playerSerial()} 并反注册该角色在调度器中的全部状态。
   *
   * @param scheduler 目标增益调度器，可为 {@code null}
   * @param session 断线或清理中的玩家会话，可为 {@code null}
   * @return 实际触发 {@link BuffTickScheduler#removeActor(int)} 时返回 {@code true}，否则返回 {@code false}
   */
  public static boolean onSessionDetach(BuffTickScheduler scheduler, Session session) {
    if (scheduler == null || session == null) {
      return false;
    }
    return evictActor(scheduler, session.playerSerial());
  }
}
