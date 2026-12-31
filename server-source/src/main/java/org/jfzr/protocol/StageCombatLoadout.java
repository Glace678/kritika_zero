// 【模块职责】在权威入口绑定关卡属性、战斗公式与怪物属性。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.nio.file.Path;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.data.Database;
import org.jfzr.session.Session;

final class StageCombatLoadout {
  /** Called from a validated stage-start or a locally generated first-play entry. */
  static void bindCombat(StageCombatState room,
      Database db,
      Path resources,
      Session clientSession,
      int stageLevel,
      int level,
      String difficulty) {
    StageCombatCoordinator.requireLiveRoomOwner(room, clientSession);
    if (!room.detached && !room.towerSession.hasTower()) {
      bindCombatOnWriter(room, db, resources, clientSession, stageLevel, level, difficulty);
      return;
    }
    synchronized (room) {
      bindCombatOnWriter(room, db, resources, clientSession, stageLevel, level, difficulty);
    }
  }

  static void bindCombatOnWriter(StageCombatState room,
      Database db,
      Path resources,
      Session clientSession,
      int stageLevel,
      int level,
      String difficulty) {
    room.roleLevel = Math.max(1, level);
    if (room.formulas != null
        && java.util.Objects.equals(room.boundRun, clientSession.dungeonRunId())
        && java.util.Objects.equals(room.boundStage, clientSession.currentStage())
        && room.boundDifficulty == clientSession.dungeonDifficulty()) {
      return;
    }

    if (room.physics.enabled()) {
      room.activePreload = org.jfzr.physics.StagePreloadCache.get(db);
    }

    room.combatDb = db;
    room.combatResources = resources;
    room.casts.reset();
    StageCombatCoordinator.clearBlessings(room);
    room.blessings = new org.jfzr.combat.SkillBlessings(room, clientSession);
    room.modifiers.clear();
    room.geometry.reset();
    room.physics.clear();
    if (room.physics.enabled()) {
      room.sectors.refreshPhysicsForSector(clientSession, room.sectors.sectorOf(clientSession));
    }
    var balanceProfile = org.jfzr.balance.SingleplayerBalanceProfile.resolve(db.solo());
    room.toughness.configure(db, resources, room.towerSession.current != null ? "NORMAL" : difficulty, balanceProfile);
    room.geometry.useVerticalTravel(room.toughness.enabled());
    var data = FormulaTables.load(resources);
    room.formulas =
        new NpcCombatStatsResolver(
            db,
            data,
            room.towerSession.current != null ? room.towerSession.current.level() : stageLevel,
            room.towerSession.current != null ? "NORMAL" : difficulty,
            room.towerSession.current != null,
            balanceProfile);
    room.damageEngine = new DamageFormulaEngine(data, balanceProfile, Boolean.getBoolean("jfzr.p14.zenithDamage"));
    room.soloRaid =
        db.solo().enabled()
                && Boolean.getBoolean("jfzr.p9.raid")
                && room.towerSession.current == null
                && clientSession.currentStage() != null
            ? org.jfzr.feature.SoloRaidDirector.catalog(resources).get(clientSession.currentStage())
            : null;
    room.raidStarted = System.nanoTime();
    room.boundRun = clientSession.dungeonRunId();
    room.boundStage = clientSession.currentStage();
    room.boundDifficulty = clientSession.dungeonDifficulty();
    room.casts.bindPractice(db, resources, clientSession);
    room.roster.opponents.clear();
    room.roster.phaseStarted.clear();
  }

  static void bindSpawn(StageCombatState room,
      Session clientSession,
      int serial,
      String npc,
      byte[] scene,
      int hpOffset,
      int maxHpOffset,
      int levelOffset) {
    if (clientSession == null
        || clientSession.villageEntry()
        || room.formulas == null
        || clientSession.isTrialMentor(serial)
        || NpcClassifier.kindOf(npc) != NpcClassifier.Kind.HOSTILE) {
      return;
    }

    var found = room.formulas.get(npc);
    if (found.isEmpty()) {
      return;
    }
    // Untyped scenery is not a damageable target.
    var stats = found.get();
    if (stats.actor().stats().getOrDefault("Unhitable", 0d) > 0) {
      room.sectors.alive.remove(serial);
    }

    if (room.towerSession.current != null) {
      var floor = room.towerSession.current.rule();
      var actor = stats.actor();
      var vals = new java.util.HashMap<>(actor.stats());
      vals.computeIfPresent("AttackPower", (bindSpawnKey, v) -> v * floor.attack());
      vals.put("DamageMinusRate", floor.reduction());
      double hp = stats.maxHp() * floor.hp();
      if (!Double.isFinite(hp) || hp > Long.MAX_VALUE) {
        throw new IllegalArgumentException("Tower HP overflow");
      }

      stats =
          new NpcCombatStatsResolver.Stats(
              Math.max(1, (long) hp),
              new DamageFormulaEngine.Actor(room.towerSession.current.level(), false, actor.rank(), vals));
    }
    if (room.soloRaid != null) {
      var currentActor = stats.actor();
      var tuned = new java.util.HashMap<>(currentActor.stats());
      tuned.computeIfPresent("AttackPower", (ignoredStatusKey, v) -> v * room.soloRaid.attackScale());
      stats =
          new NpcCombatStatsResolver.Stats(
              Math.max(1, Math.round(stats.maxHp() * room.soloRaid.hpScale())),
              new DamageFormulaEngine.Actor(
                  currentActor.level(), false, currentActor.rank(), tuned));
    }
    room.roster.opponents.put(serial, new StageMonsterRoster.Opponent(npc, stats));
    room.toughness.register(serial, npc, stats);
    // ServerFrameCatalog explicitly excludes both spawn opcodes. sendRaw calls this on the
    // newly synthesized spawn body for THIS room, before encryption and delivery.
    var buffer = java.nio.ByteBuffer.wrap(scene).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    double remaining = room.roster.monsterHp(serial);
    long shown =
        remaining < 0 ? stats.maxHp() : (long) Math.clamp(remaining, 0d, (double) stats.maxHp());
    buffer.putLong(hpOffset, shown);
    buffer.putLong(maxHpOffset, stats.maxHp());
    if (levelOffset >= 0) {
      buffer.putInt(levelOffset, stats.actor().level());
    }

    room.monsterHealth.setMaximum(serial, (double) stats.maxHp());
  }
}
