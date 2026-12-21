// 【模块职责】用原版公式与房间记录结算目标生命值变化。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import org.jfzr.session.Session;
import static org.jfzr.protocol.StageCombatState.log;

final class StageTargetDamage {
  static double damageTarget(StageCombatState room,
      Session clientSession, int targetSerial, int attackerSerial, double inputDamage) {
    if (targetSerial == 0 || !Double.isFinite(inputDamage) || inputDamage <= 0) {
      return -1.0;
    } else if (!clientSession.isTrialMentor(targetSerial)
        && (!clientSession.isTrialMentor(attackerSerial)
            || clientSession.questNpcId(targetSerial) != null)) {
      if (targetSerial == clientSession.playerSerial()) {
        double playerHealth = clientSession.combatPlayerHp();
        double maximumHealth = clientSession.actorStatusValues().getOrDefault("MaxHp", 0.0);
        if (Double.isFinite(maximumHealth) && !(maximumHealth <= 0.0)) {
          if (playerHealth < 0.0) {
            playerHealth = maximumHealth;
          }

          playerHealth = Math.min(playerHealth, maximumHealth);
          double previousHp = playerHealth;
          playerHealth = Math.max(0.0, playerHealth - inputDamage);
          if (previousHp > playerHealth) {
            clientSession.stageRoom().metrics().hitTaken(playerHealth == 0.0);
          }

          clientSession.combatPlayerHp(playerHealth);
          if (playerHealth == 0) {
            StageCombatCoordinator.clearBlessings(room);
          }
          log.info(
              "[combat] ★★★下发 0xE776 ChangeHpResult target={} Hp={} ← 玩家被 {} 命中",
              new Object[] {targetSerial, playerHealth, attackerSerial});
          return playerHealth;
        } else {
          log.warn("[combat] Player HP pending authoritative MaxHp serial={}", targetSerial);
          return -1.0;
        }
      } else {
        double monsterHealth = room.roster.monsterHp(targetSerial);
        if (monsterHealth < 0.0) {
          monsterHealth = room.roster.monsterMaxHp(targetSerial);
        }

        if (monsterHealth <= 0.0) {
          log.info("[combat] target={} 血量已为 0，忽略本次命中（不重复下发）", targetSerial);
          return -1.0;
        } else {
          double remainingHealth = Math.max(0.0, monsterHealth - inputDamage);
          room.roster.monsterHp(targetSerial, remainingHealth);
          String targetDescription =
              room.roster.namesBySerial.containsKey(targetSerial)
                  ? "\u602a\u7269"
                  : "\u672a\u91c7\u96c6 Serial\uff08\u6309\u602a\u7269\u515c\u5e95\uff09";
          log.info(
              "[combat] ★★★下发 0xE776 ChangeHpResult target={} Hp={} ({}) 上限={} 伤害={} ← {} 被 {} 命中",
              new Object[] {
                targetSerial,
                remainingHealth,
                monsterHealth + "\u2192" + remainingHealth,
                room.roster.monsterMaxHp(targetSerial),
                (long) inputDamage,
                targetDescription,
                attackerSerial
              });
          if (remainingHealth <= 0.0
              && room.onMonsterDeath(clientSession, targetSerial)
              && !room.isBossSector(clientSession)) {
            clientSession.monsterDeathOpenedDoor(true);
          }

          return remainingHealth;
        }
      }
    } else {
      return -1.0;
    }
  }
}
