// 【模块职责】根据已登记目标和技能处理命中、受击与状态差值。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.RegisteredProjectileCatalog;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import static org.jfzr.protocol.CombatHandler.log;

final class StageProjectileContact {
  private static final java.util.concurrent.atomic.AtomicBoolean ENFORCE_FLAG_WARNED =
      new java.util.concurrent.atomic.AtomicBoolean();

  static int onHitReport(StageCombatState room,
      Session clientSession, byte[] payload, BiConsumer<Integer, byte[]> sendPacket) {
    if (!StageCombatState.OUTPUT.enabled()) {
      log.info(
          "[combat] 0xA6B8"
              + " \u547d\u4e2d\u4e0a\u62a5\uff08\u6218\u6597\u5e94\u7b54\u5df2\u5173\u95ed\uff09len={}",
          payload == null ? 0 : payload.length);
      return 0;
    }
    if (payload == null || payload.length < 12) {
      log.info(
          "[combat] 0xA6B8 len={} \u8fc7\u77ed\uff0c\u5ffd\u7565",
          payload == null ? 0 : payload.length);
      return 0;
    }
    int reportId = StageCombatWire.readU32(payload, 0);
    if (reportId != 960267203) {
      log.info(
          "[combat] 0xA6B8 \u9b54\u6570=0x{} \u2260 0x{} \u21d2 \u53ea\u8bb0\u5f55",
          Integer.toHexString(reportId),
          Integer.toHexString(960267203));
      return 0;
    }
    int claimedHits = StageCombatWire.readU32(payload, 4);
    int availableHits = (payload.length - 8 - 3) / 109;
    int hitCount = Math.min(claimedHits, Math.max(0, availableHits));
    log.info(
        "[combat] \u26050xA6B8 RequestProjectileHit count={} \u53ef\u89e3\u6790={} len={}",
        new Object[] {claimedHits, hitCount, payload.length});
    room.monsterHealth.requireOwner();
    int appliedHits = 0;

    for (int hitIndex = 0; hitIndex < hitCount; hitIndex++) {
      if (clientSession != null && clientSession.isRevoked()) {
        break;
      }
      if (applyProjectileContact(room, clientSession, payload, 8 + hitIndex * 109, sendPacket)) {
        appliedHits++;
      }
    }
    return appliedHits;
  }

  static boolean applyProjectileContact(StageCombatState room,
      Session clientSession,
      byte[] payload,
      int hitOffset,
      BiConsumer<Integer, byte[]> sendPacket) {
    int targetSerial = StageCombatWire.readU32(payload, hitOffset + 8);
    int attackerSerial = StageCombatWire.readU32(payload, hitOffset + 12);
    // Projectiles can request a contact, never choose the damage, critical or back-attack
    // bonus.
    if (clientSession == null
        || clientSession.villageEntry()
        || room.damageEngine == null
        || targetSerial == attackerSerial) {
      return false;
    }

    boolean fromPlayer = attackerSerial == clientSession.playerSerial(),
        toPlayer = targetSerial == clientSession.playerSerial();
    if (fromPlayer == toPlayer) {
      return false;
    }

    int npcSerial = fromPlayer ? targetSerial : attackerSerial;
    var opponent = room.roster.opponents.get(npcSerial);
    if (opponent == null
        || room.roster.destroyed.containsKey(npcSerial)
        || room.roster.monsterHp(npcSerial) == 0
        || clientSession.combatPlayerHp() == 0) {
      return false;
    }

    var npc = opponent.stats();
    if (!fromPlayer && npc.actor().stats().getOrDefault("AttackPower", 0d) <= 0) {
      return false;
    }

    long now = System.nanoTime();
    var stats = room.modifiers.apply(StageCombatCoordinator.panel(room, clientSession, now), now);
    if (!Double.isFinite(stats.getOrDefault("AttackPower", 0d))
        || stats.getOrDefault("AttackPower", 0d) <= 0) {
      return false;
    }

    var player = new DamageFormulaEngine.Actor(room.roleLevel, true, "PLAYER", stats);
    var rng = ThreadLocalRandom.current();
    var target = fromPlayer ? npc.actor() : player;
    if (!room.damageEngine.canContact(
        target.stats().getOrDefault("Unhitable", 0d) > 0 ? "UNHITABLE" : "",
        target.stats().getOrDefault("Airborne", 0d) > 0 ? "AIR" : "STAND",
        "",
        "ALL",
        "")) {
      return false;
    }

    return applyValidatedProjectileContact(room,
        clientSession,
        sendPacket,
        targetSerial,
        attackerSerial,
        fromPlayer,
        npcSerial,
        npc,
        player,
        target,
        rng,
        now);
  }

  static boolean applyValidatedProjectileContact(StageCombatState room,
      Session clientSession,
      BiConsumer<Integer, byte[]> sendPacket,
      int targetSerial,
      int attackerSerial,
      boolean fromPlayer,
      int npcSerial,
      NpcCombatStatsResolver.Stats npc,
      DamageFormulaEngine.Actor player,
      DamageFormulaEngine.Actor target,
      ThreadLocalRandom rng,
      long now) {
    var skill = fromPlayer ? room.casts.take(now) : null;
    boolean back = fromPlayer && room.geometry.behind(npcSerial, now);
    var attack = projectileAttack(room, npcSerial, npc, skill, back, now);
    double authoritativeDamage =
        room.damageEngine
            .roll(
                fromPlayer ? player : npc.actor(),
                fromPlayer ? npc.actor() : player,
                attack,
                rng.nextDouble(),
                rng.nextDouble())
            .amount();
    // 新公式已把破韧并入战术区，绝不再乘一次老脆弱系数。
    double adjustment = 1;
    if (fromPlayer && !room.damageEngine.usesZenith()) {
      adjustment = room.toughness.multiplier(npcSerial, now);
    }
    if (fromPlayer) {
      authoritativeDamage *= adjustment;
    }

    if (fromPlayer && room.soloRaid != null && "BOSS".equals(npc.actor().rank())) {
      double ratio = room.roster.monsterHp(npcSerial) / (double) npc.maxHp();
      double bonus =
          room.soloRaid.phaseSupport(
              Math.clamp(ratio, 0, 1),
              Math.max(0, System.nanoTime() - room.raidStarted) / 1_000_000_000L);
      authoritativeDamage *= bonus;
      adjustment *= bonus;
    }
    String skillId = skill == null ? null : skill.skillId();
    if (!projectileContactAllowed(room, clientSession, fromPlayer, npcSerial, authoritativeDamage, skillId)) {
      emitCorrectiveHp(room, clientSession, targetSerial, attackerSerial, sendPacket);
      return false;
    }
    return finishProjectileContact(room,
        clientSession,
        sendPacket,
        targetSerial,
        attackerSerial,
        fromPlayer,
        npcSerial,
        skill,
        back,
        now,
        authoritativeDamage);
  }

  static DamageFormulaEngine.Attack projectileAttack(StageCombatState room,
      int npcSerial,
      NpcCombatStatsResolver.Stats npc,
      org.jfzr.combat.SkillCast.Contact skill,
      boolean back,
      long now) {
    return new DamageFormulaEngine.Attack(
        skill == null ? 1 : skill.rate(),
        back,
        false,
        skill == null ? "" : skill.element(),
        skill == null ? "" : skill.physical(),
        room.toughness.armored(npcSerial, now, npc.actor().stats().getOrDefault("SuperArmor", 0d) > 0),
        npc.actor().stats().getOrDefault("CounterWindow", 0d) > 0,
        false,
        room.damageEngine.usesZenith() && isBroken(room, npcSerial, now));
  }

  static boolean isBroken(StageCombatState room, int npcSerial, long now) {
    var gauge = room.toughness.snapshot(npcSerial, now);
    return gauge != null && gauge.broken();
  }

  private static final double MAX_PROJECTILE_RANGE = 4000.0;
  private static final double DEFAULT_PROJECTILE_RANGE = 1500.0;
  private static final String RANGE_FAIL_CLOSED_PROP = "jfzr.l14.projectileRangeFailClosed";

  static boolean projectileContactAllowed(
      StageCombatState room, Session clientSession, boolean fromPlayer, int npcSerial, double authoritativeDamage) {
    return projectileContactAllowed(room, clientSession, fromPlayer, npcSerial, authoritativeDamage, null);
  }

  static boolean projectileContactAllowed(
      StageCombatState room, Session clientSession, boolean fromPlayer, int npcSerial,
      double authoritativeDamage, String skillId) {
    if (!Double.isFinite(authoritativeDamage) || authoritativeDamage < 0.0) {
      return false;
    }
    if (!StageCombatState.CHECK_DAMAGE || !fromPlayer || clientSession == null) {
      return true;
    }
    Vec origin = finitePosition(clientSession.scenePosition());
    if (origin == null) {
      return rejectGeometry(room, clientSession, npcSerial, 50, 0.0, 1.0);
    }
    Vec targetPos = resolveTargetPosition(room, clientSession, npcSerial);
    if (targetPos == null) {
      return false;
    }
    double maxRange = resolveMaxProjectileRange(room, skillId);
    var rangeSignal = CombatConsistencyValidator.range(origin, targetPos, 0, 0, maxRange, 1200.0, 300L);
    if (!rangeSignal.allowedEvent()) {
      if (room != null) {
        room.rejectedTamperCount.merge(npcSerial, 1L, Long::sum);
      }
      recordIntegrityViolation(room, clientSession, rangeSignal);
      boolean failClosed = Boolean.parseBoolean(System.getProperty(RANGE_FAIL_CLOSED_PROP, "true"));
      return !failClosed && !FairPlayReportBridge.enforceReportsEnabled();
    }
    if (room != null && room.physics != null && room.physics.enabled() && room.physics.blocked(origin, targetPos)) {
      return rejectGeometry(room, clientSession, npcSerial, 60, 1.0, 0.0);
    }
    return true;
  }

  private static Vec resolveTargetPosition(StageCombatState room, Session clientSession, int npcSerial) {
    float[] rawTarget = clientSession.lootPosition(npcSerial);
    if (isZeroPosition(rawTarget)) {
      rejectGeometry(room, clientSession, npcSerial, 60, 0.0, 1.0);
      return null;
    }
    if (rawTarget != null) {
      Vec targetPos = finitePosition(rawTarget);
      if (targetPos == null) {
        rejectGeometry(room, clientSession, npcSerial, 50, 0.0, 1.0);
        return null;
      }
      if (room != null) {
        room.roster.recordValidPosition(npcSerial, rawTarget);
      }
      return targetPos;
    }
    Vec cached = room == null ? null : finitePosition(room.roster.lastValidPosition(npcSerial));
    if (cached == null) {
      rejectGeometry(room, clientSession, npcSerial, 40, 0.0, 1.0);
    }
    return cached;
  }

  private static double resolveMaxProjectileRange(StageCombatState room, String skillId) {
    if (room != null && room.combatResources != null && skillId != null && !skillId.isBlank()) {
      double configured = RegisteredProjectileCatalog.maxRange(room.combatResources, skillId);
      if (Double.isFinite(configured) && configured > 0.0) {
        return Math.min(MAX_PROJECTILE_RANGE, configured);
      }
    }
    return DEFAULT_PROJECTILE_RANGE;
  }

  private static boolean rejectGeometry(
      StageCombatState room, Session clientSession, int npcSerial, int weight, double observed, double allowed) {
    if (room != null) {
      room.rejectedTamperCount.merge(npcSerial, 1L, Long::sum);
    }
    recordIntegrityViolation(room, clientSession, new Signal(Signal.Kind.GEOMETRY, weight, observed, allowed, false));
    return false;
  }

  private static boolean isZeroPosition(float[] pos) {
    return pos != null && pos.length >= 3 && pos[0] == 0.0f && pos[1] == 0.0f && pos[2] == 0.0f;
  }

  private static Vec finitePosition(float[] pos) {
    if (pos == null || pos.length < 3 || isZeroPosition(pos)
        || !Float.isFinite(pos[0]) || !Float.isFinite(pos[1]) || !Float.isFinite(pos[2])) {
      return null;
    }
    return new Vec(pos[0], pos[1], pos[2]);
  }

  private static void recordIntegrityViolation(
      StageCombatState room, Session clientSession, Signal event) {
    if (room == null || room.combatDb == null || clientSession == null || clientSession.characterId() <= 0) {
      return;
    }
    long owner = clientSession.characterId();
    var policy =
        new org.jfzr.fairplay.FairPlayEnforcementEngine.Policy(
            org.jfzr.admin.ServerTuning.factor(room.combatDb, "observe"),
            org.jfzr.admin.ServerTuning.factor(room.combatDb, "correct"),
            org.jfzr.admin.ServerTuning.factor(room.combatDb, "quarantine"),
            org.jfzr.admin.ServerTuning.factor(room.combatDb, "suspend"),
            30000);
    String remoteIp = extractRemoteIp(clientSession);
    org.jfzr.fairplay.FairPlayEnforcementEngine.Decision decision = null;
    try {
      var scorer =
          org.jfzr.fairplay.FairPlayRiskRegistry.engineFor(
              room.combatDb, clientSession.account(), owner, policy);
      decision = scorer.assessMonotonic(owner, System.currentTimeMillis(), event);
      boolean enforce = resolveEnforcement(room, decision, owner);
      long banId =
          org.jfzr.fairplay.FairPlayBanStore.enforceDecision(
              room.combatDb, null, decision, clientSession.account(), remoteIp, enforce);
      if (banId > 0) {
        clientSession.revoke();
        if (clientSession.channel() != null) {
          clientSession.channel().close();
        }
      }
    } catch (Exception failure) {
      // enforceDecision records SessionObservations only after WriteTxn commits, so this
      // fallback branch is the sole observation writer on persistence failure (no double-write).
      log.warn("[fairplay] Ban store failed, recording observation: {}", failure.getMessage());
      if (decision != null) {
        org.jfzr.fairplay.SessionObservations.add(room.combatDb, decision);
      }
    }
  }

  private static boolean resolveEnforcement(
      StageCombatState room, org.jfzr.fairplay.FairPlayEnforcementEngine.Decision decision, long owner) {
    String enforceProp = System.getProperty("jfzr.p9.fairplayEnforce");
    boolean tuningEnforce = org.jfzr.admin.ServerTuning.factor(room.combatDb, "enforce") >= 0.5;
    if (enforceProp != null) {
      return Boolean.parseBoolean(enforceProp) && tuningEnforce;
    }
    if (tuningEnforce
        && (decision.grade() == org.jfzr.fairplay.FairPlayEnforcementEngine.Grade.QUARANTINE
            || decision.grade() == org.jfzr.fairplay.FairPlayEnforcementEngine.Grade.AUTO_SUSPEND)
        && ENFORCE_FLAG_WARNED.compareAndSet(false, true)) {
      log.warn(
          "[fairplay] ServerTuning enforce=1 but -Djfzr.p9.fairplayEnforce is unset; "
              + "auto-ban/kick suppressed (grade={} owner={}). Pass -Djfzr.p9.fairplayEnforce=true to enable.",
          decision.grade(),
          owner);
    }
    return false;
  }

  private static String extractRemoteIp(Session clientSession) {
    if (clientSession == null || clientSession.channel() == null) {
      return "";
    }
    var addr = clientSession.channel().remoteAddress();
    if (addr instanceof java.net.InetSocketAddress isa && isa.getAddress() != null) {
      return isa.getAddress().getHostAddress();
    }
    return "";
  }

  static boolean finishProjectileContact(StageCombatState room,
      Session clientSession,
      BiConsumer<Integer, byte[]> sendPacket,
      int targetSerial,
      int attackerSerial,
      boolean fromPlayer,
      int npcSerial,
      org.jfzr.combat.SkillCast.Contact skill,
      boolean back,
      long now,
      double authoritativeDamage) {
    double hpBefore = clientSession.combatPlayerHp();
    double remainingHealth =
        StageTargetDamage.damageTarget(room, clientSession, targetSerial, attackerSerial, authoritativeDamage);
    if (!(remainingHealth < 0.0)) {
      if (fromPlayer) {
        room.toughness.accepted(npcSerial, skill, authoritativeDamage, back, now);
      }

      if (fromPlayer && remainingHealth == 0) {
        room.toughness.remove(npcSerial);
      }

      byte[] healthReply =
          StageCombatWire.buildChangeHpResult(targetSerial, remainingHealth, true, StageCombatState.OUTPUT.showUi(), attackerSerial);
      sendPacket.accept(59254, healthReply);
      if (StageCombatState.OUTPUT.projectileHit()) {
        Packet hitPacket =
            P12ConditionalS2cCodec.encodeProjectileHit(
                new P12ConditionalS2cCodec.ProjectileHitData(
                    java.util.List.of(
                        new P12ConditionalS2cCodec.HitInfoEntry(
                            targetSerial, attackerSerial,
                            Math.max(0L, Math.round(authoritativeDamage)), false, back,
                            remainingHealth == 0.0 ? 1 : 0))));
        sendPacket.accept(hitPacket.opcode(), hitPacket.body());
      }
      org.jfzr.practice.zenith.PracticeContacts.delivered(
          clientSession, fromPlayer, skill, now, authoritativeDamage, remainingHealth);
      if (targetSerial == clientSession.playerSerial() && hpBefore != 0 && remainingHealth == 0.0) {
        sendPacket.accept(ReviveCodec.PLAYER_DEAD, ReviveCodec.dead(targetSerial));
      }

      return true;
    }
    return false;
  }

  static int onPlayerStatusDelta(StageCombatState room,
      Session clientSession, String reason, BiConsumer<Integer, byte[]> sendPacket) {
    log.info("[combat] {} 上报（状态变化，非受击）⇒ 不扣血、不下发", reason);
    return 0;
  }

  /**
   * 归口说明：生产 0xA6B8 投射物命中链路已由服务端 {@code DamageFormulaEngine.roll} 权威结算、
   * 不采信客户端伤害声明；本方法仅作为 {@link StageCombatState#validateClientDamageClaim} 兼容入口保留。
   */
  static boolean validateClientDamageClaim(
      StageCombatState room,
      Session clientSession,
      int targetSerial,
      int attackerSerial,
      double claimedDamage,
      boolean claimedKill,
      double authoritativeCeiling,
      BiConsumer<Integer, byte[]> sendPacket) {
    if (!StageCombatState.CHECK_DAMAGE) {
      return true;
    }
    var signal =
        org.jfzr.fairplay.CombatConsistencyValidator.damage(claimedDamage, authoritativeCeiling);
    double currentHp = authoritativeHp(room, clientSession, targetSerial);
    boolean invalidKill = claimedKill && currentHp > 0.0 && claimedDamage < currentHp;
    if (!signal.allowedEvent() || invalidKill || currentHp == 0.0) {
      room.rejectedTamperCount.merge(targetSerial, 1L, Long::sum);
      var rejectSignal =
          signal.allowedEvent()
              ? new org.jfzr.fairplay.Signal(
                  org.jfzr.fairplay.Signal.Kind.HP,
                  100,
                  Double.isFinite(claimedDamage) ? claimedDamage : -1.0,
                  Math.max(0.0, currentHp),
                  true)
              : signal;
      recordIntegrityViolation(room, clientSession, rejectSignal);
      emitCorrectiveHp(room, clientSession, targetSerial, attackerSerial, sendPacket);
      return false;
    }
    return true;
  }

  /**
   * 归口说明：生产技能冷却门控已归口至 {@code CombatActionRouter.applySkillAndPublishMana}
   * （{@code FairPlayReportBridge.checkSkillCast}）与 {@code SkillCast.start}；单次施法可产生多段命中，
   * 不在投射物命中阶段重复计冷却，本方法仅作为 {@link StageCombatState#verifySkillCooldown} 兼容入口保留。
   */
  static boolean verifySkillCooldown(
      StageCombatState room, int actorSerial, int skillHash, long nowMs, long cooldownMs) {
    if (!StageCombatState.CHECK_DAMAGE || cooldownMs <= 0L) {
      return true;
    }
    long key = (((long) actorSerial) << 32) | (skillHash & 0xFFFFFFFFL);
    long readyAt = room.skillCooldownReadyMs.getOrDefault(key, 0L);
    if (nowMs < readyAt) {
      room.rejectedTamperCount.merge(actorSerial, 1L, Long::sum);
      return false;
    }
    room.skillCooldownReadyMs.put(key, nowMs + cooldownMs);
    return true;
  }

  /**
   * 归口说明：生产投射物命中距离校验已在 {@link #projectileContactAllowed} 中通过
   * {@code CombatConsistencyValidator.range}（受 {@code FairPlayReportBridge.enforceReportsEnabled()} 门控）接入；
   * 本方法仅作为 {@link StageCombatState#verifyHitRange} 无副作用布尔封装保留。
   */
  static boolean verifyHitRange(
      org.jfzr.physics.Vec origin, org.jfzr.physics.Vec target, double maxRange, long latencyMs) {
    if (!StageCombatState.CHECK_DAMAGE || origin == null || target == null) {
      return true;
    }
    return org.jfzr.fairplay.CombatConsistencyValidator.range(
            origin, target, 0, 0, Math.max(0.0, maxRange), 1200.0, Math.max(0L, latencyMs))
        .allowedEvent();
  }

  private static double authoritativeHp(
      StageCombatState room, Session clientSession, int targetSerial) {
    if (clientSession != null && targetSerial == clientSession.playerSerial()) {
      return clientSession.combatPlayerHp();
    }
    double hp = room.roster.monsterHp(targetSerial);
    return hp < 0.0 ? room.roster.monsterMaxHp(targetSerial) : hp;
  }

  private static void emitCorrectiveHp(
      StageCombatState room,
      Session clientSession,
      int targetSerial,
      int attackerSerial,
      BiConsumer<Integer, byte[]> sendPacket) {
    if (sendPacket == null) {
      return;
    }
    double realHp = authoritativeHp(room, clientSession, targetSerial);
    if (!Double.isFinite(realHp) || realHp < 0.0) {
      return;
    }
    byte[] corrective =
        StageCombatWire.buildChangeHpResult(targetSerial, realHp, true, false, attackerSerial);
    sendPacket.accept(59254, corrective);
  }
}
