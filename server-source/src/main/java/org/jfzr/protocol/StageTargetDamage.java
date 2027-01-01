// 【模块职责】用原版公式与房间记录结算目标生命值变化。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import static org.jfzr.protocol.CombatHandler.log;

final class StageTargetDamage {
  // 与 SkillCast.MIN_MULTI_HIT_PULSE_NANOS（50ms）对齐，避免合法多段技能命中被二次频控误拦截。
  static final long MIN_INTERVAL_NANOS = 50_000_000L;
  static final int MAX_ENTRIES_PER_ROOM = 1024;
  private static final long RETENTION_NANOS = 8_000_000_000L;
  private static final Map<StageCombatState, RoomHitRateGuard> ROOM_GUARDS =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static volatile LongSupplier nanoClock = System::nanoTime;

  private static final double MAX_ATTACK_RANGE = 4000.0;
  private static final double MAX_MOVE_SPEED = 1200.0;
  private static final long RANGE_LATENCY_MS = 300L;
  private static final long MAX_PLAYER_POSE_AGE_NANOS = 30_000_000_000L;

  static void setNanoClockForTest(LongSupplier clock) {
    nanoClock = clock == null ? System::nanoTime : clock;
  }

  static void resetNanoClockForTest() {
    nanoClock = System::nanoTime;
  }

  static boolean canDamageMonster(
      StageCombatState room, Session session, int targetSerial, int attackerSerial, double damage) {
    return canDamageMonster(
        room, session, targetSerial, attackerSerial, damage, nanoClock.getAsLong());
  }

  static boolean canDamageMonster(
      StageCombatState room,
      Session session,
      int targetSerial,
      int attackerSerial,
      double damage,
      long nowNanos) {
    if (room == null
        || session == null
        || targetSerial == 0
        || targetSerial == session.playerSerial()
        || !Double.isFinite(damage)
        || damage <= 0.0) {
      return false;
    }
    if (session.isTrialMentor(targetSerial)
        || (session.isTrialMentor(attackerSerial) && session.questNpcId(targetSerial) == null)) {
      return false;
    }
    if (!withinAuthoritativeRange(room, session, targetSerial, attackerSerial)) {
      return false;
    }
    double previous = room.roster.monsterHp(targetSerial);
    if (previous < 0.0) {
      previous = room.roster.monsterMaxHp(targetSerial);
    }
    if (previous <= 0.0) {
      return false;
    }
    return canAllowValidatedHit(room, attackerSerial, targetSerial, nowNanos);
  }

  static double damageTarget(
      StageCombatState room, Session session, int targetSerial, int attackerSerial, double damage) {
    return damageTarget(room, session, targetSerial, attackerSerial, damage, nanoClock.getAsLong());
  }

  static double damageTarget(
      StageCombatState room,
      Session session,
      int targetSerial,
      int attackerSerial,
      double damage,
      long nowNanos) {
    if (targetSerial == 0 || !Double.isFinite(damage) || damage <= 0) {
      return -1.0;
    }
    if (session.isTrialMentor(targetSerial)
        || (session.isTrialMentor(attackerSerial) && session.questNpcId(targetSerial) == null)) {
      return -1.0;
    }
    if (targetSerial == session.playerSerial()) {
      return damagePlayer(room, session, targetSerial, attackerSerial, damage, nowNanos);
    }
    return damageMonster(room, session, targetSerial, attackerSerial, damage, nowNanos);
  }

  private static double damagePlayer(
      StageCombatState room,
      Session session,
      int target,
      int attacker,
      double damage,
      long nowNanos) {
    double current = session.combatPlayerHp();
    double maximum = session.actorStatusValues().getOrDefault("MaxHp", 0.0);
    if (!Double.isFinite(maximum) || maximum <= 0.0) {
      log.warn("[combat] Player HP pending authoritative MaxHp serial={}", target);
      return -1.0;
    }
    if (!allowValidatedHit(room, attacker, target, nowNanos)) {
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
      StageCombatState room,
      Session session,
      int target,
      int attacker,
      double damage,
      long nowNanos) {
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
    if (!allowValidatedHit(room, attacker, target, nowNanos)) {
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

  private static boolean canAllowValidatedHit(
      StageCombatState room, int attackerSerial, int targetSerial, long nowNanos) {
    if (room == null || !StageCombatState.checkDamageEnabled()) {
      return true;
    }
    RoomHitRateGuard guard;
    synchronized (ROOM_GUARDS) {
      guard = ROOM_GUARDS.get(room);
    }
    if (guard == null) {
      return true;
    }
    return guard.canClaim(pairKey(attackerSerial, targetSerial), nowNanos);
  }

  private static boolean allowValidatedHit(
      StageCombatState room, int attackerSerial, int targetSerial, long nowNanos) {
    if (room == null || !StageCombatState.checkDamageEnabled()) {
      return true;
    }
    RoomHitRateGuard guard = guardFor(room);
    long pairKey = pairKey(attackerSerial, targetSerial);
    if (guard.claim(pairKey, nowNanos)) {
      return true;
    }
    log.warn(
        "[combat] 二次权威频控拦截 target={} attacker={} interval<{}ms",
        targetSerial,
        attackerSerial,
        MIN_INTERVAL_NANOS / 1_000_000L);
    return false;
  }

  private static RoomHitRateGuard guardFor(StageCombatState room) {
    synchronized (ROOM_GUARDS) {
      return ROOM_GUARDS.computeIfAbsent(room, ignored -> new RoomHitRateGuard());
    }
  }

  static long pairKey(int attackerSerial, int targetSerial) {
    return (((long) attackerSerial) << 32) | (targetSerial & 0xFFFFFFFFL);
  }

  static int trackedPairCountForTest(StageCombatState room) {
    if (room == null) {
      return 0;
    }
    RoomHitRateGuard guard;
    synchronized (ROOM_GUARDS) {
      guard = ROOM_GUARDS.get(room);
    }
    return guard == null ? 0 : guard.size();
  }

  private static final class RoomHitRateGuard {
    private final LinkedHashMap<Long, Long> lastHitByPair = new LinkedHashMap<>();

    synchronized boolean canClaim(long pairKey, long nowNanos) {
      Long last = lastHitByPair.get(pairKey);
      if (last != null) {
        return nowNanos - last >= MIN_INTERVAL_NANOS;
      }
      if (lastHitByPair.size() < MAX_ENTRIES_PER_ROOM) {
        return true;
      }
      var iterator = lastHitByPair.entrySet().iterator();
      return !iterator.hasNext() || nowNanos - iterator.next().getValue() >= MIN_INTERVAL_NANOS;
    }

    synchronized boolean claim(long pairKey, long nowNanos) {
      Long last = lastHitByPair.get(pairKey);
      if (last != null && nowNanos - last < MIN_INTERVAL_NANOS) {
        return false;
      }
      evictExpired(nowNanos);
      if (!lastHitByPair.containsKey(pairKey) && lastHitByPair.size() >= MAX_ENTRIES_PER_ROOM) {
        if (!evictOneCooledDown(nowNanos)) {
          return false;
        }
      }
      lastHitByPair.remove(pairKey);
      lastHitByPair.put(pairKey, nowNanos);
      return true;
    }

    synchronized int size() {
      return lastHitByPair.size();
    }

    private void evictExpired(long nowNanos) {
      var iterator = lastHitByPair.entrySet().iterator();
      while (iterator.hasNext()) {
        if (nowNanos - iterator.next().getValue() >= RETENTION_NANOS) {
          iterator.remove();
        } else {
          break;
        }
      }
    }

    private boolean evictOneCooledDown(long nowNanos) {
      var iterator = lastHitByPair.entrySet().iterator();
      if (!iterator.hasNext()) {
        return true;
      }
      var oldest = iterator.next();
      if (nowNanos - oldest.getValue() < MIN_INTERVAL_NANOS) {
        return false;
      }
      iterator.remove();
      return true;
    }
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
