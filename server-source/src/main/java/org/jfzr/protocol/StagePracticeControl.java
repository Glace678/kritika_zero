// 【模块职责】封装练习房双源门禁复核与房间级冷却、怪物血量、状态增幅、蓝量及免疫判定操作。
// 【上游入口与下游输出】供 P12CombatStageService、StagePracticeHandlers 与 StageVisitRequests 调用，操作 StageCombatState。
// 【线程模型与不变量】实时房间必须位于所有者事件循环且通过 PracticeResetGate；离线房间加房间监视器锁，不放开非练习副本。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 PracticeResetGateAndGmGuardsRegression、P12AllWavesRegression 与 LoopG12StageRankingEventRegression。

package org.jfzr.protocol;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.session.Session;

public final class StagePracticeControl {
  private static final Set<String> IMMUNE_KEYS =
      Set.of("BuffImmune", "Immune", "AbnormalImmune", "StatusImmune", "Unhitable");

  private StagePracticeControl() {}

  public static boolean isAuthorizedPractice(StageCombatState room, Database db, Session actor) {
    if (room == null || actor == null || db == null) {
      return false;
    }
    if (!room.detached) {
      return checkAuthorizedPractice(room, db, actor);
    }
    synchronized (room) {
      return checkAuthorizedPractice(room, db, actor);
    }
  }

  private static boolean checkAuthorizedPractice(StageCombatState room, Database db, Session actor) {
    if (actor.stageRoom().combat() != room || actor.channel() == null
        || !actor.channel().isActive() || !actor.channel().eventLoop().inEventLoop()
        || db != room.combatDb || room.towerSession.current != null
        || room.settlement.read().limitsCombat() || room.formulas == null) {
      return false;
    }
    return room.casts.permitsPractice(db, actor);
  }

  public static boolean reduceCooldowns(
      StageCombatState room, Database db, Session actor, boolean gmPrivileged, long reduceMs) {
    if (room == null || actor == null || actor.stageRoom().combat() != room) {
      return false;
    }
    if (!room.detached) {
      return reduceCooldownsLocked(room, db, actor, gmPrivileged, reduceMs);
    }
    synchronized (room) {
      return reduceCooldownsLocked(room, db, actor, gmPrivileged, reduceMs);
    }
  }

  private static boolean reduceCooldownsLocked(
      StageCombatState room, Database db, Session actor, boolean gmPrivileged, long reduceMs) {
    boolean allowed = checkAuthorizedPractice(room, db, actor) || gmPrivileged;
    if (!allowed) {
      return false;
    }
    long reduceNanos = reduceMs <= 0L ? 0L : Math.min(reduceMs, 3_600_000L) * 1_000_000L;
    room.casts.reduceCooldowns(reduceNanos);
    if (reduceMs <= 0L) {
      room.skillCooldownReadyMs.clear();
    } else {
      long nowMs = System.currentTimeMillis();
      room.skillCooldownReadyMs.entrySet().removeIf(e -> e.getValue() - reduceMs <= nowMs);
      room.skillCooldownReadyMs.replaceAll((k, v) -> v - reduceMs);
    }
    return true;
  }

  public static boolean setGmPracticeCooldownFlags(
      StageCombatState room,
      Database db,
      Session actor,
      boolean gmPrivileged,
      boolean infiniteSkill,
      boolean ignoreCooldown) {
    if (room == null || actor == null || !gmPrivileged || actor.stageRoom().combat() != room) {
      return false;
    }
    if (!room.detached) {
      return setGmPracticeCooldownFlagsLocked(room, db, actor, infiniteSkill, ignoreCooldown);
    }
    synchronized (room) {
      return setGmPracticeCooldownFlagsLocked(room, db, actor, infiniteSkill, ignoreCooldown);
    }
  }

  private static boolean setGmPracticeCooldownFlagsLocked(
      StageCombatState room,
      Database db,
      Session actor,
      boolean infiniteSkill,
      boolean ignoreCooldown) {
    if (!checkAuthorizedPractice(room, db, actor)) {
      return false;
    }
    room.casts.setGmPracticeFlags(infiniteSkill, ignoreCooldown);
    if (infiniteSkill || ignoreCooldown) {
      room.casts.reduceCooldowns(0L);
      room.skillCooldownReadyMs.clear();
    }
    return true;
  }

  public static boolean isGmPracticeInfiniteSkill(StageCombatState room) {
    return room != null && room.casts.isGmPracticeInfiniteSkill();
  }

  public static boolean isGmPracticeIgnoreCooldown(StageCombatState room) {
    return room != null && room.casts.isGmPracticeIgnoreCooldown();
  }

  public static boolean applyPracticeStatus(
      StageCombatState room, Database db, Session actor, Map<String, Double> deltas) {
    if (room == null || actor == null || deltas == null || deltas.isEmpty()) {
      return false;
    }
    if (!room.detached) {
      return applyPracticeStatusLocked(room, db, actor, deltas);
    }
    synchronized (room) {
      return applyPracticeStatusLocked(room, db, actor, deltas);
    }
  }

  private static boolean applyPracticeStatusLocked(
      StageCombatState room, Database db, Session actor, Map<String, Double> deltas) {
    if (!checkAuthorizedPractice(room, db, actor)) {
      return false;
    }
    room.modifiers.putPermanent("practice_status", deltas);
    return true;
  }

  public static Map<String, Double> effectiveStatusPanel(StageCombatState room, Session actor) {
    if (room == null || actor == null) {
      return Map.of();
    }
    return room.modifiers.apply(actor.actorStatusValues(), System.nanoTime());
  }

  public static double changeMp(
      StageCombatState room, Database db, Session actor, boolean gmPrivileged, int deltaMp) {
    if (room == null || actor == null || actor.stageRoom().combat() != room) {
      return Double.NaN;
    }
    if (!room.detached) {
      return changeMpLocked(room, db, actor, gmPrivileged, deltaMp);
    }
    synchronized (room) {
      return changeMpLocked(room, db, actor, gmPrivileged, deltaMp);
    }
  }

  private static double changeMpLocked(
      StageCombatState room, Database db, Session actor, boolean gmPrivileged, int deltaMp) {
    boolean allowed = checkAuthorizedPractice(room, db, actor) || gmPrivileged;
    if (!allowed) {
      return Double.NaN;
    }
    double maxMp = actor.actorStatusValues().getOrDefault("MaxMp", 0.0);
    if (!Double.isFinite(maxMp) || maxMp <= 0.0) {
      return Double.NaN;
    }
    double current = actor.combatPlayerMp();
    if (!Double.isFinite(current)) {
      return Double.NaN;
    }
    double base = current < 0.0 ? maxMp : current;
    double updated = Math.clamp(base + (double) deltaMp, 0.0, maxMp);
    room.casts.syncAuthoritativeMp(actor, updated);
    return updated;
  }

  public static boolean renewPractice(StageCombatState room, Database db, Session actor) {
    if (room == null || actor == null || db == null) {
      return false;
    }
    if (!room.detached) {
      return renewPracticeLocked(room, db, actor);
    }
    synchronized (room) {
      return renewPracticeLocked(room, db, actor);
    }
  }

  private static boolean renewPracticeLocked(StageCombatState room, Database db, Session actor) {
    if (!checkAuthorizedPractice(room, db, actor)) {
      return false;
    }
    room.casts.reduceCooldowns(0L);
    room.skillCooldownReadyMs.clear();
    room.modifiers.clear();
    StageCombatCoordinator.clearBlessings(room);
    restorePracticePlayerVitals(room, actor);
    restorePracticeMonsters(room, actor);
    return true;
  }

  private static void restorePracticePlayerVitals(StageCombatState room, Session actor) {
    Map<String, Double> stats = actor.actorStatusValues();
    if (stats == null || stats.isEmpty()) {
      return;
    }
    double maxHp = stats.getOrDefault("MaxHp", 0.0);
    if (Double.isFinite(maxHp) && maxHp > 0.0) {
      actor.combatPlayerHp(maxHp);
    }
    double maxMp = stats.getOrDefault("MaxMp", 0.0);
    if (Double.isFinite(maxMp) && maxMp > 0.0) {
      room.casts.syncAuthoritativeMp(actor, maxMp);
    }
  }

  private static void restorePracticeMonsters(StageCombatState room, Session actor) {
    Set<Integer> serials = new HashSet<>(room.roster.namesBySerial.keySet());
    serials.addAll(room.roster.opponents.keySet());
    int playerSerial = actor.playerSerial();
    for (int serial : serials) {
      if (serial == playerSerial) {
        continue;
      }
      double maxHp = room.monsterHealth.maximum(serial);
      StageMonsterRoster.Opponent opponent = room.roster.opponents.get(serial);
      if ((!Double.isFinite(maxHp) || maxHp <= 0.0) && opponent != null) {
        maxHp = opponent.stats().maxHp();
        room.monsterHealth.setMaximum(serial, maxHp);
      }
      if (Double.isFinite(maxHp) && maxHp > 0.0) {
        room.monsterHealth.setRemaining(serial, maxHp);
        actor.combatMonsterHp(serial, maxHp);
      }
      room.roster.destroyed.remove(serial);
      if (opponent != null
          || room.sectors.classified.get(serial) == NpcClassifier.Kind.HOSTILE) {
        room.sectors.alive.put(serial, Boolean.TRUE);
      }
      if (opponent != null) {
        room.toughness.register(serial, opponent.npcId(), opponent.stats());
      }
    }
  }

  public static boolean hasValidBuffImmune(
      StageCombatState room,
      Session actor,
      int targetSerial,
      int casterSerial,
      int hash,
      int level,
      int dupCount) {
    if (room == null || actor == null || actor.villageEntry() || actor.stageRoom().combat() != room) {
      return false;
    }
    if (targetSerial <= 0 || casterSerial <= 0 || hash == 0 || level < 1 || dupCount < 1) {
      return false;
    }
    if (!isKnownActorInRoom(room, actor, targetSerial) || !isKnownActorInRoom(room, actor, casterSerial)) {
      return false;
    }
    if (targetSerial == actor.playerSerial()) {
      return hasImmuneStat(effectiveStatusPanel(room, actor));
    }
    StageMonsterRoster.Opponent opponent = room.roster.opponents.get(targetSerial);
    return opponent != null && hasImmuneStat(opponent.stats().actor().stats());
  }

  private static boolean isKnownActorInRoom(StageCombatState room, Session actor, int serial) {
    if (serial == actor.playerSerial()) {
      double hp = actor.combatPlayerHp();
      return Double.isFinite(hp) && (hp > 0.0 || hp == -1.0);
    }
    return room.roster.namesBySerial.containsKey(serial) || room.roster.opponents.containsKey(serial);
  }

  private static boolean hasImmuneStat(Map<String, Double> stats) {
    if (stats == null || stats.isEmpty()) {
      return false;
    }
    for (String key : IMMUNE_KEYS) {
      Double val = stats.get(key);
      if (val != null && Double.isFinite(val) && val > 0.0) {
        return true;
      }
    }
    return false;
  }
}
