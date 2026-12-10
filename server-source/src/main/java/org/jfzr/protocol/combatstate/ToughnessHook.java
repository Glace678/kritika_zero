package org.jfzr.protocol.combatstate;

import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;

/**
 * 房间级怪物韧性（Toughness / SuperArmor Gauge）生命周期扩展钩子接口。
 * <p>供阶段 2（{@code S07} 韧性深化与破韧反馈子代理）无侵入挂载刷怪注册、破韧易伤倍率修正、
 * 受击削韧事件回调、领主转阶段韧性重置及扇区清空回调。
 */
public interface ToughnessHook {

  /** 当敌对 NPC 绑定出生并注册至韧性引擎后触发。 */
  default void onNpcRegistered(
      int npcSerial,
      String npcId,
      NpcCombatStatsResolver.Stats stats,
      ToughnessEngine engine) {}

  /** 在玩家命中敌对目标计算破韧易伤倍率时允许对基础倍率做额外策略修正。 */
  default double adjustToughnessMultiplier(
      int npcSerial,
      double baseMultiplier,
      SkillCast.Contact contact,
      boolean backAttack,
      long nowNanos,
      ToughnessEngine engine) {
    return baseMultiplier;
  }

  /** 当服务端权威扣血生效并完成一次有效削韧提交后触发。 */
  default void onHitAccepted(
      int npcSerial,
      SkillCast.Contact contact,
      double appliedDamage,
      boolean backAttack,
      boolean targetKilled,
      long nowNanos,
      ToughnessEngine engine) {}

  /** 当领主进入阶段转换需要恢复韧性条并授予短暂霸体保护时触发。 */
  default void onBossPhaseTransition(int bossSerial, long nowNanos, ToughnessEngine engine) {
    engine.phase(bossSerial, nowNanos);
  }

  /** 当房间切换扇区或重置清场状态时触发。 */
  default void onSectorReset(ToughnessEngine engine) {}
}
