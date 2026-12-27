// 【模块职责】用原版公式与房间记录结算目标生命值变化。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import org.jfzr.session.Session;
import static org.jfzr.protocol.CombatHandler.log;

final class StageTargetDamage {
  static double damageTarget(
      StageCombatState room, Session session, int targetSerial, int attackerSerial, double damage) {
    if (targetSerial == 0 || !Double.isFinite(damage) || damage <= 0) {
      return -1.0;
    }
    if (session.isTrialMentor(targetSerial)
        || (session.isTrialMentor(attackerSerial) && session.questNpcId(targetSerial) == null)) {
      return -1.0;
    }
    if (targetSerial == session.playerSerial()) {
      return damagePlayer(room, session, targetSerial, attackerSerial, damage);
    }
    return damageMonster(room, session, targetSerial, attackerSerial, damage);
  }

  private static double damagePlayer(
      StageCombatState room, Session session, int target, int attacker, double damage) {
    double current = session.combatPlayerHp();
    double maximum = session.actorStatusValues().getOrDefault("MaxHp", 0.0);
    if (!Double.isFinite(maximum) || maximum <= 0.0) {
      log.warn("[combat] Player HP pending authoritative MaxHp serial={}", target);
      return -1.0;
    }
    double previous = current < 0.0 ? maximum : Math.min(current, maximum);
    double remaining = Math.max(0.0, previous - damage);
    if (previous > remaining) {
      session.stageRoom().metrics().hitTaken(remaining == 0.0);
    }
    session.combatPlayerHp(remaining);
    if (remaining == 0.0) {
      StageCombatCoordinator.clearBlessings(room);
    }
    log.info("[combat] ★★★下发 0xE776 ChangeHpResult target={} Hp={} ← 玩家被 {} 命中",
        target, remaining, attacker);
    return remaining;
  }

  private static double damageMonster(
      StageCombatState room, Session session, int target, int attacker, double damage) {
    double previous = room.roster.monsterHp(target);
    if (previous < 0.0) {
      previous = room.roster.monsterMaxHp(target);
    }
    if (previous <= 0.0) {
      log.info("[combat] target={} 血量已为 0，忽略本次命中（不重复下发）", target);
      return -1.0;
    }
    double remaining = Math.max(0.0, previous - damage);
    room.roster.monsterHp(target, remaining);
    String description = room.roster.namesBySerial.containsKey(target) ? "怪物" : "未采集 Serial（按怪物兜底）";
    log.info("[combat] ★★★下发 0xE776 ChangeHpResult target={} Hp={} ({}) 上限={} 伤害={} ← {} 被 {} 命中",
        target, remaining, previous + "→" + remaining, room.roster.monsterMaxHp(target),
        (long) damage, description, attacker);

    // Death must be registered even when this sector's door is controlled by the boss result.
    if (remaining <= 0.0 && room.onMonsterDeath(session, target) && !room.isBossSector(session)) {
      session.monsterDeathOpenedDoor(true);
    }
    return remaining;
  }
}
