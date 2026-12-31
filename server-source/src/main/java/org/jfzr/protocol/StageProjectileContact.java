// 【模块职责】根据已登记目标和技能处理命中、受击与状态差值。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.NativeShotProfile;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.RegisteredProjectileCatalog;
import org.jfzr.combat.SkillCast;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import static org.jfzr.protocol.CombatHandler.log;

final class StageProjectileContact {
  static final int FLAG_KILL = 1 << 0;
  static final int FLAG_COUNTER = 1 << 1;
  static final int FLAG_AIRBORNE = 1 << 2;
  static final int FLAG_TOUGHNESS_BROKEN = 1 << 3;
  static final String ALLOW_LEGACY_22B_PROJECTILE_HIT_PROP =
      "jfzr.combat.allowLegacy22bProjectileHit";
  private static final long POSITION_MAX_AGE_NANOS = 2_000_000_000L;
  private static final double AIRBORNE_MIN_LIFT = 20.0;
  private static final double AIRBORNE_VERTICAL_REACH = 400.0;
  private static final java.util.concurrent.atomic.AtomicBoolean ENFORCE_FLAG_WARNED =
      new java.util.concurrent.atomic.AtomicBoolean();
  static final double MAX_UNREGISTERED_MELEE_RANGE = 350.0;
  static final int MAX_UNREGISTERED_MELEE_HITS_PER_WINDOW = 3;
  static final long UNREGISTERED_MELEE_WINDOW_NANOS = 100_000_000L;
  static final long FLIGHT_LATENCY_TOLERANCE_NANOS = 150_000_000L;
  private static final int MAX_TRACKED_CASTS = 64;
  private static final long CAST_LEDGER_TTL_NANOS = 30_000_000_000L;
  private static final Map<StageCombatState, ContactLedger> LEDGERS = new WeakHashMap<>();

  private record CastKey(int playerSerial, long castId) {}

  private static final class CastRecord {
    final int maxPierce;
    final double speed;
    final long firstObservedNanos;
    final Vec launchOrigin;
    final double firstHitDistance;
    int consumedHits;

    CastRecord(int maxPierce, double speed, long firstObservedNanos, Vec launchOrigin, double firstHitDistance) {
      this.maxPierce = maxPierce;
      this.speed = speed;
      this.firstObservedNanos = firstObservedNanos;
      this.launchOrigin = launchOrigin;
      this.firstHitDistance = firstHitDistance;
    }
  }

  private record ResolvedTarget(Vec position, boolean driftRejected) {}

  private static final class ContactLedger {
    long entryGeneration;
    Vec lastAcceptedOrigin;
    final Map<CastKey, CastRecord> casts =
        new LinkedHashMap<>(16, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<CastKey, CastRecord> eldest) {
            return size() > MAX_TRACKED_CASTS;
          }
        };
    int meleePlayerSerial;
    long meleeWindowStartNanos;
    int meleeWindowHits;

    ContactLedger(long entryGeneration) {
      this.entryGeneration = entryGeneration;
    }

    void resetSector(long nextGeneration) {
      entryGeneration = nextGeneration;
      lastAcceptedOrigin = null;
      casts.clear();
      meleePlayerSerial = 0;
      meleeWindowStartNanos = 0L;
      meleeWindowHits = 0;
    }
  }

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
    boolean airborne = isTargetAirborne(room, fromPlayer, npcSerial, target, now);
    if (!room.damageEngine.canContact(
        target.stats().getOrDefault("Unhitable", 0d) > 0 ? "UNHITABLE" : "",
        airborne ? "AIR" : "STAND",
        "",
        "ALL",
        "")) {
      return false;
    }

    return applyValidatedProjectileContact(room, clientSession, sendPacket, targetSerial,
        attackerSerial, fromPlayer, npcSerial, npc, player, airborne, rng, now);
  }

  /**
   * 只读浮空判定契约：结合目标属性与服务端观测高度判断目标是否处于浮空状态。
   * 当前仅用于命中可达性检查与 0xCC65 的 {@link #FLAG_AIRBORNE} 标志位；
   * 浮空增伤系数与原生击退/浮空向量广播需分别由边界外公式组（DamageFormulaEngine）与协议组协同接入。
   */
  static boolean isTargetAirborne(
      StageCombatState room, boolean fromPlayer, int npcSerial,
      DamageFormulaEngine.Actor target, long now) {
    if (target.stats().getOrDefault("Airborne", 0d) > 0) {
      return true;
    }
    if (!fromPlayer) {
      return false;
    }
    org.jfzr.physics.Vec playerPos =
        room.geometry.latestAcceptedPosition(now, POSITION_MAX_AGE_NANOS);
    StageCombatCoordinator.NpcHeight height =
        StageCombatCoordinator.npcHeight(room, npcSerial, now, POSITION_MAX_AGE_NANOS);
    if (playerPos == null || height == null) {
      return false;
    }
    return org.jfzr.combat.HitFeedbackValidator.airborneAboveGround(
        playerPos.y(), height.currentY(), height.groundY(),
        AIRBORNE_MIN_LIFT, AIRBORNE_VERTICAL_REACH);
  }

  static boolean applyValidatedProjectileContact(StageCombatState room, Session clientSession,
      BiConsumer<Integer, byte[]> sendPacket, int targetSerial, int attackerSerial,
      boolean fromPlayer, int npcSerial, NpcCombatStatsResolver.Stats npc,
      DamageFormulaEngine.Actor player, DamageFormulaEngine.Actor target,
      ThreadLocalRandom rng, long now) {
    boolean airborne = isTargetAirborne(room, fromPlayer, npcSerial, target, now);
    return applyValidatedProjectileContact(room, clientSession, sendPacket, targetSerial,
        attackerSerial, fromPlayer, npcSerial, npc, player, airborne, rng, now);
  }

  static boolean applyValidatedProjectileContact(StageCombatState room, Session clientSession,
      BiConsumer<Integer, byte[]> sendPacket, int targetSerial, int attackerSerial,
      boolean fromPlayer, int npcSerial, NpcCombatStatsResolver.Stats npc,
      DamageFormulaEngine.Actor player, boolean airborne, ThreadLocalRandom rng, long now) {
    long exBefore = room.casts.exContactsTaken();
    var skill = fromPlayer ? room.casts.take(now) : null;
    boolean exHit = fromPlayer && room.casts.exContactsTaken() > exBefore;
    boolean back = fromPlayer && room.geometry.behind(npcSerial, now);
    var attack = projectileAttack(room, npcSerial, npc, skill, back, now);
    DamageFormulaEngine.Damage rolled =
        room.damageEngine.roll(
            fromPlayer ? player : npc.actor(),
            fromPlayer ? npc.actor() : player,
            attack,
            rng.nextDouble(),
            rng.nextDouble());
    double authoritativeDamage = rolled.amount();
    boolean critical = rolled.critical();
    boolean counter = fromPlayer && attack.counter();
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
    if (!verifyContactAndAuthority(
            room, clientSession, fromPlayer, targetSerial, npcSerial, authoritativeDamage, skill, now)) {
      emitCorrectiveHp(room, clientSession, targetSerial, attackerSerial, sendPacket);
      return false;
    }
    return finishProjectileContact(room, clientSession, sendPacket, targetSerial, attackerSerial,
        fromPlayer, exHit, npcSerial, skill, critical, back, counter, airborne, now,
        authoritativeDamage);
  }

  static DamageFormulaEngine.Attack projectileAttack(StageCombatState room, int npcSerial,
      NpcCombatStatsResolver.Stats npc, org.jfzr.combat.SkillCast.Contact skill,
      boolean back, long now) {
    boolean counter =
        StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, now)
            || npc.actor().stats().getOrDefault("CounterWindow", 0d) > 0;
    return new DamageFormulaEngine.Attack(
        skill == null ? 1 : skill.rate(),
        back,
        false,
        skill == null ? "" : skill.element(),
        skill == null ? "" : skill.physical(),
        room.toughness.armored(npcSerial, now, npc.actor().stats().getOrDefault("SuperArmor", 0d) > 0),
        counter,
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
      StageCombatState room,
      Session clientSession,
      boolean fromPlayer,
      int npcSerial,
      double authoritativeDamage,
      long now) {
    return projectileContactAllowed(
        room, clientSession, fromPlayer, npcSerial, authoritativeDamage, null, now);
  }

  static boolean projectileContactAllowed(
      StageCombatState room, Session clientSession, boolean fromPlayer, int npcSerial, double authoritativeDamage) {
    return projectileContactAllowed(
        room, clientSession, fromPlayer, npcSerial, authoritativeDamage, null, System.nanoTime());
  }

  static boolean projectileContactAllowed(
      StageCombatState room, Session clientSession, boolean fromPlayer, int npcSerial,
      double authoritativeDamage, String skillId) {
    return projectileContactAllowed(
        room, clientSession, fromPlayer, npcSerial, authoritativeDamage, skillId, System.nanoTime());
  }

  static boolean projectileContactAllowed(
      StageCombatState room, Session clientSession, boolean fromPlayer, int npcSerial,
      double authoritativeDamage, String skillId, long now) {
    if (!Double.isFinite(authoritativeDamage) || authoritativeDamage < 0.0) {
      return false;
    }
    if (!StageCombatState.CHECK_DAMAGE || !fromPlayer || clientSession == null) {
      return true;
    }
    Vec origin = resolveAttackerOrigin(room, clientSession, now);
    if (origin == null) {
      return rejectGeometry(room, clientSession, npcSerial, 50, 0.0, 1.0);
    }
    ResolvedTarget target = resolveTargetPosition(room, clientSession, npcSerial);
    if (target == null || target.position() == null) {
      return false;
    }
    return projectileContactAllowedWithResolved(room, clientSession, npcSerial, skillId, origin, target);
  }

  private static boolean verifyContactAndAuthority(
      StageCombatState room,
      Session clientSession,
      boolean fromPlayer,
      int targetSerial,
      int npcSerial,
      double authoritativeDamage,
      SkillCast.Contact skill,
      long now) {
    if (!Double.isFinite(authoritativeDamage) || authoritativeDamage < 0.0) {
      return false;
    }
    if (!StageCombatState.CHECK_DAMAGE || !fromPlayer || clientSession == null) {
      return true;
    }
    Vec origin = resolveAttackerOrigin(room, clientSession, now);
    if (origin == null) {
      return rejectGeometry(room, clientSession, npcSerial, 50, 0.0, 1.0);
    }
    ResolvedTarget target = resolveTargetPosition(room, clientSession, npcSerial);
    if (target == null || target.position() == null) {
      return false;
    }
    String skillId = skill == null ? null : skill.skillId();
    if (!projectileContactAllowedWithResolved(room, clientSession, npcSerial, skillId, origin, target)) {
      return false;
    }
    if (!projectileAuthorityEnabled()) {
      return true;
    }
    return verifyProjectileAuthorityWithResolved(
        room, clientSession, targetSerial, skill, origin, target.position(), now);
  }

  private static boolean projectileContactAllowedWithResolved(
      StageCombatState room,
      Session clientSession,
      int npcSerial,
      String skillId,
      Vec origin,
      ResolvedTarget target) {
    Vec targetPos = target.position();
    double maxRange = resolveMaxProjectileRange(room, skillId);
    var rangeSignal = CombatConsistencyValidator.range(origin, targetPos, 0, 0, maxRange, 1200.0, 300L);
    if (!rangeSignal.allowedEvent()) {
      if (room != null) {
        room.rejectedTamperCount.merge(npcSerial, 1L, Long::sum);
      }
      recordIntegrityViolation(room, clientSession, rangeSignal);
      boolean failClosed = Boolean.parseBoolean(System.getProperty(RANGE_FAIL_CLOSED_PROP, "true"));
      return !target.driftRejected() && !failClosed && !FairPlayReportBridge.enforceReportsEnabled();
    }
    if (target.driftRejected()) {
      return false;
    }
    if (room != null && room.physics != null && room.physics.enabled() && room.physics.blocked(origin, targetPos)) {
      return rejectGeometry(room, clientSession, npcSerial, 60, 1.0, 0.0);
    }
    return true;
  }

  private static Vec resolveAttackerOrigin(
      StageCombatState room, Session clientSession, long now) {
    if (room != null) {
      Vec latest =
          room.geometry == null
              ? null
              : room.geometry.latestAcceptedPosition(now, POSITION_MAX_AGE_NANOS);
      ContactLedger ledger = ledgerFor(room);
      synchronized (ledger) {
        syncLedgerGeneration(room, ledger);
        if (latest != null) {
          ledger.lastAcceptedOrigin = latest;
          return latest;
        }
        if (ledger.lastAcceptedOrigin != null) {
          return ledger.lastAcceptedOrigin;
        }
      }
    }
    if (hasMovementViolationSignal(FairPlayReportBridge.lastSignal(clientSession))
        || hasMovementViolationSignal(FairPlayReportBridge.lastMovementSignal(clientSession))) {
      return null;
    }
    return finitePosition(clientSession.scenePosition());
  }

  private static boolean hasMovementViolationSignal(Signal signal) {
    if (signal == null || signal.allowedEvent()) {
      return false;
    }
    Signal.Kind kind = signal.kind();
    return kind == Signal.Kind.DISCONTINUITY
        || kind == Signal.Kind.SPEED
        || kind == Signal.Kind.GEOMETRY
        || kind == Signal.Kind.FLIGHT;
  }

  private static boolean projectileAuthorityEnabled() {
    return !"false".equalsIgnoreCase(System.getProperty("jfzr.p14.projectileAuthority"));
  }

  private static ContactLedger ledgerFor(StageCombatState room) {
    ContactLedger ledger;
    long generation = room.sectors == null ? 0L : room.sectors.entryGeneration;
    synchronized (LEDGERS) {
      ledger = LEDGERS.computeIfAbsent(room, r -> new ContactLedger(generation));
    }
    synchronized (ledger) {
      syncLedgerGeneration(room, ledger);
    }
    return ledger;
  }

  private static void syncLedgerGeneration(StageCombatState room, ContactLedger ledger) {
    long generation = room.sectors == null ? 0L : room.sectors.entryGeneration;
    if (ledger.entryGeneration != generation) {
      ledger.resetSector(generation);
    }
  }

  private static boolean verifyProjectileAuthorityWithResolved(
      StageCombatState room,
      Session clientSession,
      int targetSerial,
      SkillCast.Contact skill,
      Vec origin,
      Vec targetPos,
      long now) {
    ContactLedger ledger = ledgerFor(room);
    synchronized (ledger) {
      syncLedgerGeneration(room, ledger);
      if (skill == null) {
        return verifyUnregisteredMelee(room, clientSession, targetSerial, origin, targetPos, ledger, now);
      }
      return verifyRegisteredCast(room, clientSession, targetSerial, skill, origin, targetPos, ledger, now);
    }
  }

  private static boolean verifyUnregisteredMelee(
      StageCombatState room,
      Session clientSession,
      int targetSerial,
      Vec origin,
      Vec targetPos,
      ContactLedger ledger,
      long now) {
    if (origin != null && targetPos != null) {
      double dist = distance(origin, targetPos);
      if (dist > MAX_UNREGISTERED_MELEE_RANGE) {
        rejectTamper(
            room,
            clientSession,
            targetSerial,
            new Signal(Signal.Kind.RANGE, 60, dist, MAX_UNREGISTERED_MELEE_RANGE, false));
        return false;
      }
    }
    int playerSerial = clientSession.playerSerial();
    if (ledger.meleePlayerSerial != playerSerial
        || now - ledger.meleeWindowStartNanos >= UNREGISTERED_MELEE_WINDOW_NANOS
        || now < ledger.meleeWindowStartNanos) {
      ledger.meleePlayerSerial = playerSerial;
      ledger.meleeWindowStartNanos = now;
      ledger.meleeWindowHits = 0;
    }
    if (ledger.meleeWindowHits >= MAX_UNREGISTERED_MELEE_HITS_PER_WINDOW) {
      rejectTamper(
          room,
          clientSession,
          targetSerial,
          new Signal(
              Signal.Kind.RATE, 60, ledger.meleeWindowHits + 1, MAX_UNREGISTERED_MELEE_HITS_PER_WINDOW, false));
      return false;
    }
    ledger.meleeWindowHits++;
    return true;
  }

  private static boolean verifyRegisteredCast(
      StageCombatState room,
      Session clientSession,
      int targetSerial,
      SkillCast.Contact skill,
      Vec origin,
      Vec targetPos,
      ContactLedger ledger,
      long now) {
    evictExpiredCasts(ledger, now);
    CastKey key = new CastKey(clientSession.playerSerial(), skill.castId());
    CastRecord record = ledger.casts.get(key);
    if (record == null) {
      RegisteredProjectileCatalog.ProjectileSpec spec =
          RegisteredProjectileCatalog.spec(room.combatResources, skill.skillId());
      double firstDist = (origin != null && targetPos != null) ? distance(origin, targetPos) : 0.0;
      record = new CastRecord(spec.maxPierce(), spec.speed(), now, origin, firstDist);
      ledger.casts.put(key, record);
    }
    if (record.consumedHits >= record.maxPierce) {
      rejectTamper(
          room,
          clientSession,
          targetSerial,
          new Signal(Signal.Kind.RATE, 60, record.consumedHits + 1, record.maxPierce, false));
      return false;
    }
    if (!verifyFlightTime(room, clientSession, targetSerial, record, targetPos, now)) {
      return false;
    }
    record.consumedHits++;
    return true;
  }

  private static boolean verifyFlightTime(
      StageCombatState room,
      Session clientSession,
      int targetSerial,
      CastRecord record,
      Vec targetPos,
      long now) {
    if (record.consumedHits <= 0 || record.speed <= 0.0 || record.launchOrigin == null || targetPos == null) {
      return true;
    }
    double deltaDistance = distance(record.launchOrigin, targetPos) - record.firstHitDistance;
    long minDeltaFlightNanos =
        NativeShotProfile.minFlightTimeNanos(deltaDistance, record.speed, FLIGHT_LATENCY_TOLERANCE_NANOS);
    long elapsedNanos = Math.max(0L, now - record.firstObservedNanos);
    if (elapsedNanos < minDeltaFlightNanos) {
      rejectTamper(
          room,
          clientSession,
          targetSerial,
          new Signal(Signal.Kind.FLIGHT, 60, elapsedNanos / 1_000_000.0, minDeltaFlightNanos / 1_000_000.0, false));
      return false;
    }
    return true;
  }

  private static void evictExpiredCasts(ContactLedger ledger, long now) {
    ledger.casts.entrySet().removeIf(entry -> now - entry.getValue().firstObservedNanos > CAST_LEDGER_TTL_NANOS);
  }

  private static void rejectTamper(
      StageCombatState room, Session clientSession, int targetSerial, Signal signal) {
    room.rejectedTamperCount.merge(targetSerial, 1L, Long::sum);
    recordIntegrityViolation(room, clientSession, signal);
  }

  private static double distance(Vec a, Vec b) {
    double dx = a.x() - b.x();
    double dy = a.y() - b.y();
    double dz = a.z() - b.z();
    return Math.sqrt(dx * dx + dy * dy + dz * dz);
  }

  private static ResolvedTarget resolveTargetPosition(
      StageCombatState room, Session clientSession, int npcSerial) {
    float[] rawTarget = clientSession.lootPosition(npcSerial);
    if (isZeroPosition(rawTarget)) {
      rejectGeometry(room, clientSession, npcSerial, 60, 0.0, 1.0);
      return null;
    }
    if (rawTarget != null && finitePosition(rawTarget) == null) {
      rejectGeometry(room, clientSession, npcSerial, 50, 0.0, 1.0);
      return null;
    }
    if (room == null) {
      Vec direct = finitePosition(rawTarget);
      if (direct == null) {
        rejectGeometry(room, clientSession, npcSerial, 40, 0.0, 1.0);
        return null;
      }
      return new ResolvedTarget(direct, false);
    }
    StageMonsterRoster.BoundedPositionResult bounded =
        room.roster.resolveBoundedPosition(clientSession, npcSerial, rawTarget);
    if (bounded.driftRejected()) {
      rejectGeometry(room, clientSession, npcSerial, 60, bounded.observed(), bounded.allowed());
    }
    Vec resolved = finitePosition(bounded.position());
    if (resolved == null) {
      rejectGeometry(room, clientSession, npcSerial, 40, 0.0, 1.0);
      return null;
    }
    return new ResolvedTarget(resolved, bounded.driftRejected());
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
    Map<String, Double> tuningSnapshot = org.jfzr.admin.ServerTuning.snapshot(room.combatDb);
    var policy = FairPlayReportBridge.policyFromSnapshot(tuningSnapshot);
    String remoteIp = extractRemoteIp(clientSession);
    org.jfzr.fairplay.FairPlayEnforcementEngine.Decision decision = null;
    boolean shouldKick = false;
    try {
      var scorer =
          org.jfzr.fairplay.FairPlayRiskRegistry.engineFor(
              room.combatDb, clientSession.account(), owner, policy);
      decision = scorer.assessMonotonic(owner, System.currentTimeMillis(), event);
      boolean enforce = resolveEnforcement(tuningSnapshot, decision, owner);
      shouldKick =
          enforce
              && (decision.grade() == org.jfzr.fairplay.FairPlayEnforcementEngine.Grade.QUARANTINE
                  || decision.grade() == org.jfzr.fairplay.FairPlayEnforcementEngine.Grade.AUTO_SUSPEND);
      long banId =
          org.jfzr.fairplay.FairPlayBanStore.enforceDecision(
              room.combatDb, null, decision, clientSession.account(), remoteIp, enforce);
      if (banId > 0 || shouldKick) {
        kickSession(clientSession);
      }
    } catch (Exception failure) {
      // enforceDecision records SessionObservations only after WriteTxn commits, so this
      // fallback branch is the sole observation writer on persistence failure (no double-write).
      log.warn("[fairplay] Ban store failed, recording observation: {}", failure.getMessage());
      if (decision != null) {
        try {
          org.jfzr.fairplay.SessionObservations.add(room.combatDb, decision);
        } catch (Exception fallbackFailure) {
          log.warn(
              "[fairplay] Fallback observation write failed: {}",
              fallbackFailure.getMessage());
        }
      }
      if (shouldKick) {
        kickSession(clientSession);
      }
    }
  }

  private static void kickSession(Session clientSession) {
    clientSession.revoke();
    if (clientSession.channel() != null) {
      clientSession.channel().close();
    }
  }

  private static boolean resolveEnforcement(
      Map<String, Double> tuningSnapshot,
      org.jfzr.fairplay.FairPlayEnforcementEngine.Decision decision,
      long owner) {
    String enforceProp = System.getProperty("jfzr.p9.fairplayEnforce");
    boolean tuningEnforce = tuningSnapshot.getOrDefault("enforce", 1.0) >= 0.5;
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

  static boolean finishProjectileContact(StageCombatState room, Session clientSession,
      BiConsumer<Integer, byte[]> sendPacket, int targetSerial, int attackerSerial,
      boolean fromPlayer, int npcSerial, org.jfzr.combat.SkillCast.Contact skill,
      boolean critical, boolean back, boolean counter, boolean airborne,
      long now, double authoritativeDamage) {
    return finishProjectileContact(room, clientSession, sendPacket, targetSerial, attackerSerial,
        fromPlayer, false, npcSerial, skill, critical, back, counter, airborne, now,
        authoritativeDamage);
  }

  static boolean finishProjectileContact(StageCombatState room, Session clientSession,
      BiConsumer<Integer, byte[]> sendPacket, int targetSerial, int attackerSerial,
      boolean fromPlayer, boolean exHit, int npcSerial, org.jfzr.combat.SkillCast.Contact skill,
      boolean critical, boolean back, boolean counter, boolean airborne,
      long now, double authoritativeDamage) {
    double hpBefore = clientSession.combatPlayerHp();
    boolean applyToughness =
        fromPlayer
            && willApplyMonsterDamage(
                room, clientSession, targetSerial, attackerSerial, authoritativeDamage);
    org.jfzr.combat.ToughnessEngine.Snapshot toughnessAfter = null;
    if (applyToughness) {
      room.toughness.accepted(npcSerial, skill, authoritativeDamage, back, now);
      toughnessAfter = room.toughness.snapshot(npcSerial, now);
    }
    double remainingHealth =
        StageTargetDamage.damageTarget(room, clientSession, targetSerial, attackerSerial, authoritativeDamage);
    if (remainingHealth < 0.0) {
      return false;
    }
    boolean toughnessBroken = false;
    if (fromPlayer) {
      toughnessBroken =
          (toughnessAfter != null && toughnessAfter.broken()) || isBroken(room, npcSerial, now);
      emitToughnessEdgeAndCleanup(room, npcSerial, toughnessAfter, remainingHealth, sendPacket);
      StageCombatCoordinator.recordPlayerHit(room, now);
      if (remainingHealth == 0.0) {
        StageCombatCoordinator.updateNpcCounterWindow(room, npcSerial, false, 0L);
      }
      if (!exHit && clientSession.characterId() > 0) {
        room.casts.recordAuthoritativeHits(clientSession.characterId(), 1);
        Phase8GameplayRouter.chargeServerAwakeningGauge(clientSession.characterId(), 10L);
      }
    } else if (targetSerial == clientSession.playerSerial()
        && (hpBefore < 0.0 || remainingHealth < hpBefore)) {
      StageCombatCoordinator.recordPlayerDamaged(room);
    }

    byte[] healthReply = StageCombatWire.buildChangeHpResult(
        targetSerial, remainingHealth, true, StageCombatState.OUTPUT.showUi(), attackerSerial);
    sendPacket.accept(59254, healthReply);
    if (StageCombatState.OUTPUT.projectileHit() && isLegacy22bProjectileHitAllowed()) {
      int hitFlags = encodeHitFlags(remainingHealth == 0.0, counter, airborne, toughnessBroken);
      Packet hitPacket = P12ConditionalS2cCodec.encodeProjectileHit(
          new P12ConditionalS2cCodec.ProjectileHitData(java.util.List.of(
              new P12ConditionalS2cCodec.HitInfoEntry(
                  targetSerial, attackerSerial,
                  Math.max(0L, Math.round(authoritativeDamage)), critical, back, hitFlags))));
      sendPacket.accept(hitPacket.opcode(), hitPacket.body());
    }
    org.jfzr.practice.zenith.PracticeContacts.delivered(
        clientSession, fromPlayer, skill, now, authoritativeDamage, remainingHealth);
    if (targetSerial == clientSession.playerSerial() && hpBefore != 0 && remainingHealth == 0.0) {
      sendPacket.accept(ReviveCodec.PLAYER_DEAD, ReviveCodec.dead(targetSerial));
    }
    return true;
  }

  private static boolean isLegacy22bProjectileHitAllowed() {
    return Boolean.parseBoolean(System.getProperty(ALLOW_LEGACY_22B_PROJECTILE_HIT_PROP, "false"));
  }

  private static int encodeHitFlags(
      boolean kill, boolean counter, boolean airborne, boolean toughnessBroken) {
    int flags = 0;
    if (kill) {
      flags |= FLAG_KILL;
    }
    if (counter) {
      flags |= FLAG_COUNTER;
    }
    if (airborne) {
      flags |= FLAG_AIRBORNE;
    }
    if (toughnessBroken) {
      flags |= FLAG_TOUGHNESS_BROKEN;
    }
    return flags;
  }

  private static boolean willApplyMonsterDamage(
      StageCombatState room,
      Session clientSession,
      int targetSerial,
      int attackerSerial,
      double damage) {
    if (targetSerial == 0
        || targetSerial == clientSession.playerSerial()
        || !Double.isFinite(damage)
        || damage <= 0.0) {
      return false;
    }
    if (clientSession.isTrialMentor(targetSerial)
        || (clientSession.isTrialMentor(attackerSerial)
            && clientSession.questNpcId(targetSerial) == null)) {
      return false;
    }
    double previous = room.roster.monsterHp(targetSerial);
    if (previous < 0.0) {
      previous = room.roster.monsterMaxHp(targetSerial);
    }
    return previous > 0.0;
  }

  private static void emitToughnessEdgeAndCleanup(
      StageCombatState room,
      int npcSerial,
      org.jfzr.combat.ToughnessEngine.Snapshot after,
      double remainingHealth,
      BiConsumer<Integer, byte[]> sendPacket) {
    if (remainingHealth != 0.0) {
      return;
    }
    if (sendPacket != null && after != null) {
      for (Packet frame : org.jfzr.combat.CombatFeedbackSync.frames(after)) {
        sendPacket.accept(frame.opcode(), frame.body());
      }
    }
    room.toughness.remove(npcSerial);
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
   * {@code CombatConsistencyValidator.range}（Fail-Closed 拦截超距与缺失坐标）接入；
   * 本方法仅作为 {@link StageCombatState#verifyHitRange} 无副作用布尔封装保留。
   */
  static boolean verifyHitRange(
      org.jfzr.physics.Vec origin, org.jfzr.physics.Vec target, double maxRange, long latencyMs) {
    if (!StageCombatState.CHECK_DAMAGE) {
      return true;
    }
    if (origin == null || target == null) {
      return false;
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
