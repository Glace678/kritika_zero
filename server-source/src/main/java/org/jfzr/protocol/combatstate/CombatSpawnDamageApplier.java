package org.jfzr.protocol.combatstate;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 怪物出生属性回写、韧性注册与权威目标扣血/受击评分结算辅助器。
 */
public final class CombatSpawnDamageApplier {
  private static final Logger log = LoggerFactory.getLogger(CombatHandler.class);

  private CombatSpawnDamageApplier() {}

  /**
   * 在刷怪帧下发前绑定敌对怪物属性、注入混沌之塔倍率修正、注册韧性条并原地回写权威血量与等级。
   */
  public static void bindSpawn(
      Session session,
      int actorSerial,
      String npcId,
      byte[] scenePayload,
      int hpOffset,
      int maxHpOffset,
      int levelOffset,
      NpcCombatStatsResolver formulas,
      ChaosTower tower,
      Map<Integer, NpcCombatStatsResolver.Stats> opponents,
      ToughnessEngine toughness,
      List<ToughnessHook> toughnessHooks,
      WaveSpawnAdvanceTracker waveTracker) {
    if (session == null
        || session.villageEntry()
        || formulas == null
        || session.isTrialMentor(actorSerial)
        || NpcClassifier.kindOf(npcId) != NpcClassifier.Kind.HOSTILE) {
      return;
    }
    var resolved = formulas.get(npcId);
    if (resolved.isEmpty()) {
      return;
    }
    NpcCombatStatsResolver.Stats stats = resolved.get();
    if (stats.actor().stats().getOrDefault("Unhitable", 0.0) > 0.0) {
      waveTracker.removeSectorAlive(actorSerial);
    }
    if (tower != null) {
      var floorRule = tower.rule();
      var baseActor = stats.actor();
      Map<String, Double> scaledStats = new HashMap<>(baseActor.stats());
      scaledStats.computeIfPresent("AttackPower", (ignoredKey, attackPower) -> attackPower * floorRule.attack());
      scaledStats.put("DamageMinusRate", floorRule.reduction());
      double scaledHp = stats.maxHp() * floorRule.hp();
      if (!Double.isFinite(scaledHp) || scaledHp > Long.MAX_VALUE) {
        throw new IllegalArgumentException("Tower HP overflow");
      }
      stats = new NpcCombatStatsResolver.Stats(
          Math.max(1L, (long) scaledHp),
          new DamageFormulaEngine.Actor(tower.level(), false, baseActor.rank(), scaledStats));
    }
    opponents.put(actorSerial, stats);
    toughness.register(actorSerial, npcId, stats);
    for (ToughnessHook hook : toughnessHooks) {
      hook.onNpcRegistered(actorSerial, npcId, stats, toughness);
    }

    ByteBuffer buffer = ByteBuffer.wrap(scenePayload).order(ByteOrder.LITTLE_ENDIAN);
    double remainingHp = session.combatMonsterHp(actorSerial);
    long displayedHp = remainingHp < 0.0
        ? stats.maxHp()
        : (long) Math.clamp(remainingHp, 0.0, (double) stats.maxHp());
    buffer.putLong(hpOffset, displayedHp);
    buffer.putLong(maxHpOffset, stats.maxHp());
    if (levelOffset >= 0) {
      buffer.putInt(levelOffset, stats.actor().level());
    }
    waveTracker.recordMonsterMaxHp(actorSerial, (double) stats.maxHp());
  }

  /**
   * 对玩家或怪物目标执行权威扣血、记录受击死亡指标并联动怪物死亡清场判定。
   */
  public static double applyDamageToTarget(
      Session session,
      int targetSerial,
      int attackerSerial,
      double damageAmount,
      ToughnessEngine toughness,
      WaveSpawnAdvanceTracker waveTracker,
      StageClearSettlementSnapshot settlementSnapshot) {
    if (targetSerial == 0) {
      return -1.0;
    }
    if (session.isTrialMentor(targetSerial)
        || (session.isTrialMentor(attackerSerial) && session.questNpcId(targetSerial) == null)) {
      return -1.0;
    }
    if (targetSerial == session.playerSerial()) {
      double currentHp = session.combatPlayerHp();
      double authoritativeMaxHp = session.actorStatusValues().getOrDefault("MaxHp", 0.0);
      if (!Double.isFinite(authoritativeMaxHp) || authoritativeMaxHp <= 0.0) {
        log.warn("[combat] Player HP pending authoritative MaxHp serial={}", targetSerial);
        return -1.0;
      }
      if (currentHp < 0.0) {
        currentHp = authoritativeMaxHp;
      }
      currentHp = Math.min(currentHp, authoritativeMaxHp);
      double previousHp = currentHp;
      currentHp = Math.max(0.0, currentHp - damageAmount);
      if (previousHp > currentHp) {
        session.stageRoom().metrics().hitTaken(currentHp == 0.0);
      }
      session.combatPlayerHp(currentHp);
      log.info("[combat] ★★★下发 0xE776 ChangeHpResult target={} Hp={} ← 玩家被 {} 命中", targetSerial, currentHp, attackerSerial);
      return currentHp;
    }

    double monsterHp = session.combatMonsterHp(targetSerial);
    if (monsterHp < 0.0) {
      monsterHp = waveTracker.monsterMaxHp(targetSerial);
    }
    if (monsterHp <= 0.0) {
      log.info("[combat] target={} 血量已为 0，忽略本次命中（不重复下发）", targetSerial);
      return -1.0;
    }
    double nextHp = Math.max(0.0, monsterHp - damageAmount);
    session.combatMonsterHp(targetSerial, nextHp);
    String targetLabel = waveTracker.isKnownMonsterSerial(targetSerial) ? "怪物" : "未采集 Serial（按怪物兜底）";
    log.info(
        "[combat] ★★★下发 0xE776 ChangeHpResult target={} Hp={} ({}) 上限={} 伤害={} ← {} 被 {} 命中",
        targetSerial, nextHp, monsterHp + "→" + nextHp, waveTracker.monsterMaxHp(targetSerial),
        (long) damageAmount, targetLabel, attackerSerial);
    if (nextHp <= 0.0
        && settlementSnapshot.onMonsterDeath(session, targetSerial, waveTracker, toughness)
        && !settlementSnapshot.isBossSector(session)) {
      session.monsterDeathOpenedDoor(true);
    }
    return nextHp;
  }
}
