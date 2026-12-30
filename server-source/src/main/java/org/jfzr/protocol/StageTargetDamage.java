// 【模块职责】用原版公式与房间记录结算目标生命值变化。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import static org.jfzr.protocol.CombatHandler.log;

final class StageTargetDamage {
  private static final double MAX_ATTACK_RANGE = 4000.0;
  private static final double MAX_MOVE_SPEED = 1200.0;
  private static final long RANGE_LATENCY_MS = 300L;
  private static final long MAX_PLAYER_POSE_AGE_NANOS = 30_000_000_000L;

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
    if (!withinAuthoritativeRange(room, session, target, attacker)) {
      return -1.0;
    }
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

  private static boolean withinAuthoritativeRange(
      StageCombatState room, Session session, int target, int attacker) {
    if (!StageCombatState.checkDamageEnabled()
        || room == null
        || session == null
        || attacker != session.playerSerial()) {
      return true;
    }
    float[] targetRaw = session.lootPosition(target);
    if (hasNonFinite(targetRaw)) {
      log.warn("[combat] 拒绝非有限目标坐标 target={} attacker={}", target, attacker);
      return false;
    }
    Vec authoritativeOrigin =
        room.geometry.latestAcceptedPosition(System.nanoTime(), MAX_PLAYER_POSE_AGE_NANOS);
    Vec origin = authoritativeOrigin;
    if (origin == null) {
      float[] sceneRaw = session.scenePosition();
      if (hasNonFinite(sceneRaw)) {
        log.warn("[combat] 拒绝非有限玩家坐标 target={} attacker={}", target, attacker);
        return false;
      }
      origin = toFiniteVec(sceneRaw, false);
    }
    Vec targetPos = toFiniteVec(targetRaw, authoritativeOrigin != null);
    if (origin == null || targetPos == null) {
      return true;
    }
    var rangeSignal =
        CombatConsistencyValidator.range(
            origin, targetPos, 0, 0, MAX_ATTACK_RANGE, MAX_MOVE_SPEED, RANGE_LATENCY_MS);
    if (!rangeSignal.allowedEvent()) {
      String source = authoritativeOrigin != null ? "geometry" : "scene";
      log.warn(
          "[combat] 拒绝超距命中 target={} attacker={} distance={} maxRange={} source={}",
          target,
          attacker,
          Math.round(rangeSignal.observed()),
          Math.round(rangeSignal.allowed()),
          source);
      return false;
    }
    return true;
  }

  private static boolean hasNonFinite(float[] pos) {
    if (pos == null) {
      return false;
    }
    int limit = Math.min(pos.length, 3);
    for (int i = 0; i < limit; i++) {
      if (!Float.isFinite(pos[i])) {
        return true;
      }
    }
    return false;
  }

  private static Vec toFiniteVec(float[] pos, boolean allowZero) {
    if (pos == null || pos.length < 3) {
      return null;
    }
    if (!allowZero && pos[0] == 0.0f && pos[1] == 0.0f && pos[2] == 0.0f) {
      return null;
    }
    return new Vec(pos[0], pos[1], pos[2]);
  }
}
