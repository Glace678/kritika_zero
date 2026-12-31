// 【模块职责】实现分级怪物 AI 有限状态机，区分普通、精英与领主战斗节奏。
// 【上游入口与下游输出】由 MonsterAiScheduler 周期驱动 tick，产出状态转换事件与 0x66DC 同步载荷。
// 【线程模型与不变量】单个 Brain 实例由所属调度器或房间锁串行访问；死亡态不可逆，血量钳制在 [0, maxHp]。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阶段阈值或前摇时长后须重跑 PhaseCCombatAiRegression。
package org.jfzr.combat.ai;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;
import org.jfzr.protocol.P12ConditionalS2cCodec;

/**
 * Tiered finite-state machine for authoritative server-side monster AI.
 * Supports NORMAL, ELITE, and BOSS profiles across ten combat states.
 */
public final class MonsterAiBrain {
  public enum State {
    IDLE,
    PATROL,
    AGGRO,
    APPROACH,
    TELEGRAPH,
    ATTACK,
    COMBO,
    RECOVER,
    ENRAGE,
    DEAD
  }

  public enum Tier {
    NORMAL,
    ELITE,
    BOSS
  }

  public record TierProfile(
      Tier tier,
      double aggroRange,
      double attackRange,
      double preferredRange,
      double moveSpeed,
      long telegraphMs,
      long recoverMs,
      long skillCooldownMs,
      int maxComboSteps,
      double enrageHpThreshold,
      boolean hasAoeTelegraph,
      boolean hasInterruptWindow) {

    public static TierProfile forTier(Tier tier) {
      if (tier == Tier.BOSS) {
        return new TierProfile(
            Tier.BOSS, 900.0, 260.0, 180.0, 210.0, 900L, 650L, 3500L, 3, 0.50, true, true);
      }
      if (tier == Tier.ELITE) {
        return new TierProfile(
            Tier.ELITE, 700.0, 210.0, 140.0, 190.0, 700L, 800L, 4500L, 3, 0.0, false, false);
      }
      return new TierProfile(
          Tier.NORMAL, 500.0, 150.0, 100.0, 130.0, 1200L, 1400L, 0L, 1, 0.0, false, false);
    }
  }

  public record AiEvent(
      int serial,
      Tier tier,
      State fromState,
      State toState,
      int phase,
      int comboStep,
      boolean aoeTelegraph,
      boolean interruptWindow,
      boolean counterWindow,
      String skillId,
      double posX,
      double posZ,
      double dirX,
      double dirZ,
      long timestampMs) {}

  private static final long AGGRO_HOLD_MS = 250L;
  private static final long ATTACK_HOLD_MS = 220L;
  private static final long ENRAGE_HOLD_MS = 600L;
  private static final long PATROL_WAIT_MS = 2000L;
  private static final long PATROL_STEP_MS = 1800L;
  private static final long NO_TIMESTAMP_MS = Long.MIN_VALUE / 4;
  private static final long DAMAGED_PURSUIT_GRACE_MS = 4000L;
  private static final long LEASH_DISENGAGE_COOLDOWN_MS = 1500L;
  private static final double PATROL_RADIUS = 120.0;
  private static final double ATTACK_HIT_WINDOW_FACTOR = 1.15;
  public static final int MAX_THREAT_ENTRIES = 64;
  private static final double DISENGAGE_RANGE_FACTOR = 1.4;
  private static final double MAX_HOME_LEASH_FACTOR = 1.6;
  private static final double HOME_ARRIVAL_RADIUS = 10.0;

  private final int serial;
  private final TierProfile profile;
  private final double homeX;
  private final double homeZ;
  private double posX;
  private double posZ;
  private double dirX = 0.0;
  private double dirZ = 1.0;
  private double hp;
  private double maxHp;
  private State state = State.IDLE;
  private long stateEnteredMs;
  private long lastTickMs;
  private long lastSkillMs = NO_TIMESTAMP_MS;
  private long lastDamagedMs = NO_TIMESTAMP_MS;
  private long lastLeashDisengageMs = NO_TIMESTAMP_MS;
  private boolean returningHome;
  private int phase = 1;
  private int comboStep;
  private int patrolStep;
  private boolean enragePhase2Triggered;
  private boolean enragePhase3Triggered;
  private boolean aoeTelegraph;
  private boolean interruptWindow;
  private boolean counterWindow;
  private boolean lastAttackInHitWindow;
  private String currentSkillId = "";
  private final LinkedHashMap<Integer, Double> threatTable = new LinkedHashMap<>();
  private int currentTargetSerial;

  public MonsterAiBrain(
      int serial, Tier tier, double startX, double startZ, double maxHp, long nowMs) {
    this(serial, TierProfile.forTier(tier), startX, startZ, maxHp, nowMs);
  }

  public MonsterAiBrain(
      int serial, TierProfile profile, double startX, double startZ, double maxHp, long nowMs) {
    if (profile == null) {
      throw new IllegalArgumentException("TierProfile must not be null");
    }
    if (!Double.isFinite(maxHp) || maxHp <= 0.0) {
      throw new IllegalArgumentException("maxHp must be finite and positive");
    }
    if (!Double.isFinite(startX) || !Double.isFinite(startZ)) {
      throw new IllegalArgumentException("startX and startZ must be finite");
    }
    this.serial = serial;
    this.profile = profile;
    this.homeX = startX;
    this.homeZ = startZ;
    this.posX = startX;
    this.posZ = startZ;
    this.maxHp = maxHp;
    this.hp = maxHp;
    this.stateEnteredMs = nowMs;
    this.lastTickMs = nowMs;
  }

  public static Tier classifyTier(String rank, int level) {
    String norm = rank == null ? "" : rank.trim().toUpperCase(java.util.Locale.ROOT);
    if (norm.contains("BOSS") && !norm.contains("MIDDLE")) {
      return Tier.BOSS;
    }
    if (norm.contains("ELITE")
        || norm.contains("NAMED")
        || norm.contains("CHAMPION")
        || norm.contains("MIDDLE_BOSS")
        || level >= 40) {
      return Tier.ELITE;
    }
    return Tier.NORMAL;
  }

  public void setHp(double newHp, double newMaxHp, long nowMs) {
    if (isDead() || !Double.isFinite(newHp) || !Double.isFinite(newMaxHp) || newMaxHp <= 0.0) {
      return;
    }
    long eventNowMs = clampEventTime(nowMs);
    this.maxHp = newMaxHp;
    this.hp = Math.clamp(newHp, 0.0, newMaxHp);
    if (this.hp <= 0.0) {
      transition(State.DEAD, eventNowMs);
      return;
    }
    checkBossEnrage(eventNowMs);
  }

  public AiEvent applyDamage(double amount, long nowMs) {
    if (state == State.DEAD || !Double.isFinite(amount) || amount <= 0.0) {
      return null;
    }
    long eventNowMs = clampEventTime(nowMs);
    boolean passiveState = state == State.IDLE || state == State.PATROL;
    boolean inLeashCooldown = isInLeashCooldown(eventNowMs);
    if (passiveState && returningHome) {
      if (!inLeashCooldown) {
        return null;
      }
      hp = Math.max(1.0, hp - amount);
      return null;
    }
    hp = Math.max(0.0, hp - amount);
    if (hp <= 0.0) {
      return transition(State.DEAD, eventNowMs);
    }
    if (passiveState && inLeashCooldown) {
      return null;
    }
    AiEvent enrageEvent = checkBossEnrage(eventNowMs);
    if (enrageEvent != null) {
      lastDamagedMs = Math.max(lastDamagedMs, eventNowMs);
      returningHome = false;
      return enrageEvent;
    }
    lastDamagedMs = Math.max(lastDamagedMs, eventNowMs);
    if (passiveState) {
      returningHome = false;
      return transition(State.AGGRO, eventNowMs);
    }
    return null;
  }

  public AiEvent tryInterrupt(long nowMs) {
    if (state == State.DEAD || !interruptWindow) {
      return null;
    }
    long eventNowMs = clampEventTime(nowMs);
    interruptWindow = false;
    aoeTelegraph = false;
    counterWindow = true;
    currentSkillId = "";
    comboStep = 0;
    return transition(State.RECOVER, eventNowMs);
  }

  private long clampEventTime(long nowMs) {
    return Math.max(nowMs, Math.max(lastTickMs, stateEnteredMs));
  }

  public AiEvent applyDamage(int attackerSerial, double amount, long nowMs) {
    if (state != State.DEAD && Double.isFinite(amount) && amount > 0.0) {
      long eventNowMs = clampEventTime(nowMs);
      if (!isDamageSuppressedByReturnOrCooldown(eventNowMs)) {
        addThreat(attackerSerial, amount);
      }
    }
    return applyDamage(amount, nowMs);
  }

  private boolean isDamageSuppressedByReturnOrCooldown(long eventNowMs) {
    boolean passiveState = state == State.IDLE || state == State.PATROL;
    return passiveState && (isInLeashCooldown(eventNowMs) || returningHome);
  }

  public void addThreat(int targetSerial, double amount) {
    if (state == State.DEAD || targetSerial <= 0 || !Double.isFinite(amount) || amount <= 0.0) {
      return;
    }
    Double existing = threatTable.get(targetSerial);
    if (existing != null) {
      double updated = existing + amount;
      threatTable.put(targetSerial, Double.isFinite(updated) ? updated : Double.MAX_VALUE);
      return;
    }
    if (threatTable.size() >= MAX_THREAT_ENTRIES && !evictLowestThreatIfBelow(amount)) {
      return;
    }
    threatTable.put(targetSerial, amount);
  }

  public void removeThreat(int targetSerial) {
    if (targetSerial <= 0) {
      return;
    }
    threatTable.remove(targetSerial);
    if (currentTargetSerial == targetSerial) {
      currentTargetSerial = 0;
    }
  }

  public void clearThreat() {
    threatTable.clear();
    currentTargetSerial = 0;
  }

  public double threatOf(int targetSerial) {
    if (targetSerial <= 0) {
      return 0.0;
    }
    return threatTable.getOrDefault(targetSerial, 0.0);
  }

  public int threatTableSize() {
    return threatTable.size();
  }

  public int currentTargetSerial() {
    return currentTargetSerial;
  }

  public MonsterAiScheduler.TargetSnapshot selectTarget(
      Collection<MonsterAiScheduler.TargetSnapshot> candidates) {
    return selectTargetInternal(candidates, false);
  }

  private MonsterAiScheduler.TargetSnapshot selectTargetInternal(
      Collection<MonsterAiScheduler.TargetSnapshot> candidates, boolean allowDamagedFallback) {
    if (state == State.DEAD || candidates == null || candidates.isEmpty()) {
      clearThreat();
      return MonsterAiScheduler.TargetSnapshot.NONE;
    }
    Map<Integer, MonsterAiScheduler.TargetSnapshot> valid = collectValidCandidates(candidates);
    double maxRange = activeTargetRange();
    pruneInvalidThreats(valid, maxRange);
    MonsterAiScheduler.TargetSnapshot best = pickBestInRange(valid, maxRange);
    if (best == null && allowDamagedFallback) {
      best = pickClosestValid(valid);
    }
    if (best == null) {
      currentTargetSerial = 0;
      return MonsterAiScheduler.TargetSnapshot.NONE;
    }
    currentTargetSerial = best.serial();
    return best;
  }

  private boolean evictLowestThreatIfBelow(double incomingAmount) {
    int lowestSerial = 0;
    double lowestScore = Double.POSITIVE_INFINITY;
    for (Map.Entry<Integer, Double> entry : threatTable.entrySet()) {
      if (entry.getValue() < lowestScore) {
        lowestScore = entry.getValue();
        lowestSerial = entry.getKey();
      }
    }
    if (lowestSerial <= 0 || incomingAmount <= lowestScore) {
      return false;
    }
    threatTable.remove(lowestSerial);
    return true;
  }

  private Map<Integer, MonsterAiScheduler.TargetSnapshot> collectValidCandidates(
      Collection<MonsterAiScheduler.TargetSnapshot> candidates) {
    Map<Integer, MonsterAiScheduler.TargetSnapshot> valid = new LinkedHashMap<>();
    for (MonsterAiScheduler.TargetSnapshot candidate : candidates) {
      if (MonsterAiScheduler.TargetSnapshot.isValid(candidate)) {
        valid.put(candidate.serial(), candidate);
      }
    }
    return valid;
  }

  private double activeTargetRange() {
    boolean passive = state == State.IDLE || state == State.PATROL;
    return passive ? profile.aggroRange() : profile.aggroRange() * DISENGAGE_RANGE_FACTOR;
  }

  private void pruneInvalidThreats(
      Map<Integer, MonsterAiScheduler.TargetSnapshot> valid, double maxRange) {
    var iterator = threatTable.entrySet().iterator();
    while (iterator.hasNext()) {
      int candidateSerial = iterator.next().getKey();
      MonsterAiScheduler.TargetSnapshot snapshot = valid.get(candidateSerial);
      if (snapshot == null || distanceTo(snapshot) > maxRange) {
        iterator.remove();
      }
    }
  }

  private MonsterAiScheduler.TargetSnapshot pickBestInRange(
      Map<Integer, MonsterAiScheduler.TargetSnapshot> valid, double maxRange) {
    MonsterAiScheduler.TargetSnapshot bestThreat = null;
    double bestScore = -1.0;
    double bestThreatDist = Double.POSITIVE_INFINITY;
    MonsterAiScheduler.TargetSnapshot closest = null;
    double closestDist = Double.POSITIVE_INFINITY;
    for (MonsterAiScheduler.TargetSnapshot candidate : valid.values()) {
      double dist = distanceTo(candidate);
      if (dist > maxRange) {
        continue;
      }
      Double score = threatTable.get(candidate.serial());
      if (score != null && isBetterThreatCandidate(score, dist, candidate.serial(),
          bestThreat, bestScore, bestThreatDist)) {
        bestThreat = candidate;
        bestScore = score;
        bestThreatDist = dist;
      }
      if (isCloserCandidate(dist, candidate.serial(), closest, closestDist)) {
        closest = candidate;
        closestDist = dist;
      }
    }
    return bestThreat != null ? bestThreat : closest;
  }

  private MonsterAiScheduler.TargetSnapshot pickClosestValid(
      Map<Integer, MonsterAiScheduler.TargetSnapshot> valid) {
    MonsterAiScheduler.TargetSnapshot closest = null;
    double closestDist = Double.POSITIVE_INFINITY;
    for (MonsterAiScheduler.TargetSnapshot candidate : valid.values()) {
      double dist = distanceTo(candidate);
      if (isCloserCandidate(dist, candidate.serial(), closest, closestDist)) {
        closest = candidate;
        closestDist = dist;
      }
    }
    return closest;
  }

  private static boolean isBetterThreatCandidate(
      double score, double dist, int candidateSerial,
      MonsterAiScheduler.TargetSnapshot currentBest, double bestScore, double bestDist) {
    if (currentBest == null) {
      return true;
    }
    int scoreCmp = Double.compare(score, bestScore);
    if (scoreCmp != 0) {
      return scoreCmp > 0;
    }
    return isCloserCandidate(dist, candidateSerial, currentBest, bestDist);
  }

  private static boolean isCloserCandidate(
      double dist, int candidateSerial,
      MonsterAiScheduler.TargetSnapshot currentBest, double bestDist) {
    if (currentBest == null) {
      return true;
    }
    int distCmp = Double.compare(dist, bestDist);
    return distCmp < 0 || (distCmp == 0 && candidateSerial < currentBest.serial());
  }

  private double distanceTo(MonsterAiScheduler.TargetSnapshot target) {
    return Math.hypot(target.x() - posX, target.z() - posZ);
  }

  private boolean isInDamagedPursuit(long nowMs) {
    double homeDist = Math.hypot(posX - homeX, posZ - homeZ);
    return lastDamagedMs > NO_TIMESTAMP_MS
        && (nowMs - lastDamagedMs) <= DAMAGED_PURSUIT_GRACE_MS
        && homeDist <= profile.aggroRange() * MAX_HOME_LEASH_FACTOR;
  }

  public AiEvent tick(long nowMs, MonsterAiScheduler.TargetSnapshot target) {
    if (state == State.DEAD || nowMs < lastTickMs || nowMs < stateEnteredMs) {
      return null;
    }
    if (!MonsterAiScheduler.TargetSnapshot.isValid(target)) {
      if (target != null && target.serial() > 0) {
        removeThreat(target.serial());
      }
      currentTargetSerial = 0;
      return tick(nowMs, 0.0, 0.0, false, actor -> true);
    }
    currentTargetSerial = target.serial();
    return tick(nowMs, target.x(), target.z(), true, actor -> true);
  }

  public AiEvent tick(long nowMs, Collection<MonsterAiScheduler.TargetSnapshot> candidates) {
    return tick(nowMs, candidates, actor -> true);
  }

  AiEvent tick(long nowMs, Collection<MonsterAiScheduler.TargetSnapshot> candidates,
      Predicate<MonsterAiBrain> reserveWindup) {
    if (state == State.DEAD || nowMs < lastTickMs || nowMs < stateEnteredMs) {
      return null;
    }
    boolean allowDamagedFallback =
        state != State.IDLE && state != State.PATROL && isInDamagedPursuit(nowMs);
    MonsterAiScheduler.TargetSnapshot selected =
        selectTargetInternal(candidates, allowDamagedFallback);
    return tick(nowMs, selected.x(), selected.z(), selected.alive(), reserveWindup);
  }

  public AiEvent tick(long nowMs, double targetX, double targetZ, boolean targetAlive) {
    return tick(nowMs, targetX, targetZ, targetAlive, actor -> true);
  }

  AiEvent tick(long nowMs, double targetX, double targetZ, boolean targetAlive,
      Predicate<MonsterAiBrain> reserveWindup) {
    // A delayed observation must not spend movement time twice or replace a newer target decision.
    if (state == State.DEAD || nowMs < lastTickMs || nowMs < stateEnteredMs) {
      return null;
    }
    double dtSec = Math.clamp((nowMs - lastTickMs) / 1000.0, 0.0, 1.0);
    lastTickMs = nowMs;
    long elapsed = Math.max(0L, nowMs - stateEnteredMs);
    double dx = targetX - posX;
    double dz = targetZ - posZ;
    double dist = Math.hypot(dx, dz);
    boolean hasTarget = targetAlive && Double.isFinite(dist);
    return switch (state) {
      case IDLE -> tickIdle(nowMs, elapsed, dtSec, dist, hasTarget);
      case PATROL -> tickPatrol(nowMs, elapsed, dtSec, dist, hasTarget);
      case AGGRO -> tickAggro(nowMs, elapsed, hasTarget);
      case APPROACH -> tickApproach(nowMs, dtSec, dx, dz, dist, hasTarget, reserveWindup);
      case TELEGRAPH -> tickTelegraph(nowMs, elapsed, dx, dz, dist, hasTarget);
      case ATTACK -> tickAttack(nowMs, elapsed, dist, hasTarget);
      case COMBO -> tickCombo(nowMs, elapsed, dx, dz, dist, hasTarget);
      case RECOVER -> tickRecover(nowMs, elapsed, hasTarget);
      case ENRAGE -> tickEnrage(nowMs, elapsed, dist, hasTarget);
      case DEAD -> null;
    };
  }

  private AiEvent tickIdle(long nowMs, long elapsed, double dtSec, double dist, boolean hasTarget) {
    if (returningHome) {
      stepReturnHome(dtSec);
      if (returningHome) {
        return null;
      }
    }
    if (hasTarget && dist <= profile.aggroRange() && !isInLeashCooldown(nowMs)) {
      return transition(State.AGGRO, nowMs);
    }
    if (elapsed >= PATROL_WAIT_MS) {
      patrolStep = (patrolStep + 1) & 3;
      return transition(State.PATROL, nowMs);
    }
    return null;
  }

  private AiEvent tickPatrol(
      long nowMs, long elapsed, double dtSec, double dist, boolean hasTarget) {
    if (returningHome) {
      stepReturnHome(dtSec);
      if (returningHome) {
        return null;
      }
    }
    if (hasTarget && dist <= profile.aggroRange() && !isInLeashCooldown(nowMs)) {
      return transition(State.AGGRO, nowMs);
    }
    double angle = patrolStep * (Math.PI / 2.0);
    double destX = homeX + Math.cos(angle) * PATROL_RADIUS;
    double destZ = homeZ + Math.sin(angle) * PATROL_RADIUS;
    moveToward(destX - posX, destZ - posZ, profile.moveSpeed() * 0.45, dtSec);
    if (elapsed >= PATROL_STEP_MS) {
      return transition(State.IDLE, nowMs);
    }
    return null;
  }

  private AiEvent tickAggro(long nowMs, long elapsed, boolean hasTarget) {
    if (!hasTarget) {
      return disengageToIdle(nowMs, false);
    }
    if (elapsed >= AGGRO_HOLD_MS) {
      return transition(State.APPROACH, nowMs);
    }
    return null;
  }

  private AiEvent tickApproach(
      long nowMs, double dtSec, double dx, double dz, double dist, boolean hasTarget,
      Predicate<MonsterAiBrain> reserveWindup) {
    if (!hasTarget) {
      return disengageToIdle(nowMs, false);
    }
    double maxHomeLeash = profile.aggroRange() * MAX_HOME_LEASH_FACTOR;
    double homeDist = Math.hypot(posX - homeX, posZ - homeZ);
    if (homeDist > maxHomeLeash || !isTargetInEngageRange(nowMs, dist)) {
      return disengageToIdle(nowMs, true);
    }
    face(dx, dz);
    if (profile.tier() != Tier.NORMAL && dist < profile.preferredRange() * 0.55) {
      moveToward(-dx, -dz, profile.moveSpeed() * 0.65, dtSec);
      face(dx, dz);
      return reserveWindup.test(this) ? startTelegraph(nowMs) : null;
    }
    if (dist <= profile.attackRange()) {
      return reserveWindup.test(this) ? startTelegraph(nowMs) : null;
    }
    moveToward(dx, dz, profile.moveSpeed(), dtSec);
    double newHomeDist = Math.hypot(posX - homeX, posZ - homeZ);
    if (newHomeDist > maxHomeLeash) {
      clampToHomeLeash(maxHomeLeash, newHomeDist);
      return disengageToIdle(nowMs, true);
    }
    return null;
  }

  private AiEvent tickTelegraph(
      long nowMs, long elapsed, double dx, double dz, double dist, boolean hasTarget) {
    if (!hasTarget) {
      aoeTelegraph = false;
      interruptWindow = false;
      currentSkillId = "";
      comboStep = 0;
      return disengageToIdle(nowMs, false);
    }
    face(dx, dz);
    long effectiveTelegraph = Math.max(300L, profile.telegraphMs() - (phase - 1) * 140L);
    if (elapsed < effectiveTelegraph) {
      return null;
    }
    interruptWindow = false;
    comboStep = Math.max(1, comboStep);
    lastAttackInHitWindow = hasTarget && dist <= profile.attackRange() * ATTACK_HIT_WINDOW_FACTOR;
    return transition(State.ATTACK, nowMs);
  }

  private AiEvent tickAttack(long nowMs, long elapsed, double dist, boolean hasTarget) {
    if (elapsed < ATTACK_HOLD_MS) {
      return null;
    }
    aoeTelegraph = false;
    if (hasTarget
        && profile.tier() != Tier.NORMAL
        && comboStep < profile.maxComboSteps()
        && dist <= profile.attackRange() * 1.15) {
      comboStep++;
      currentSkillId = profile.tier() == Tier.BOSS ? "boss_combo_" + comboStep : "elite_combo_" + comboStep;
      return transition(State.COMBO, nowMs);
    }
    comboStep = 0;
    currentSkillId = "";
    return transition(State.RECOVER, nowMs);
  }

  private AiEvent tickCombo(
      long nowMs, long elapsed, double dx, double dz, double dist, boolean hasTarget) {
    if (!hasTarget || dist > profile.attackRange() * 1.35) {
      comboStep = 0;
      currentSkillId = "";
      return transition(State.RECOVER, nowMs);
    }
    face(dx, dz);
    long stepDuration = Math.max(250L, 420L - (phase - 1) * 50L);
    if (elapsed < stepDuration) {
      return null;
    }
    lastAttackInHitWindow = hasTarget && dist <= profile.attackRange() * ATTACK_HIT_WINDOW_FACTOR;
    return transition(State.ATTACK, nowMs);
  }

  private AiEvent tickRecover(long nowMs, long elapsed, boolean hasTarget) {
    long effectiveRecover = Math.max(300L, profile.recoverMs() - (phase - 1) * 100L);
    if (counterWindow) {
      effectiveRecover += 500L;
    }
    if (elapsed < effectiveRecover) {
      return null;
    }
    counterWindow = false;
    if (!hasTarget) {
      return disengageToIdle(nowMs, false);
    }
    return transition(State.APPROACH, nowMs);
  }

  private AiEvent tickEnrage(long nowMs, long elapsed, double dist, boolean hasTarget) {
    if (elapsed < ENRAGE_HOLD_MS) {
      return null;
    }
    if (!hasTarget || !isTargetInEngageRange(nowMs, dist)) {
      return disengageToIdle(nowMs, false);
    }
    currentSkillId = "";
    comboStep = 0;
    return transition(State.APPROACH, nowMs);
  }

  private AiEvent startTelegraph(long nowMs) {
    boolean skillReady =
        profile.skillCooldownMs() > 0L
            && (lastSkillMs == NO_TIMESTAMP_MS || nowMs - lastSkillMs >= profile.skillCooldownMs());
    if (skillReady) {
      lastSkillMs = nowMs;
      currentSkillId =
          profile.tier() == Tier.BOSS ? "boss_aoe_p" + phase : "elite_cleave";
    } else {
      currentSkillId = "basic_strike";
    }
    aoeTelegraph = profile.hasAoeTelegraph() && skillReady;
    interruptWindow = profile.hasInterruptWindow() && skillReady;
    comboStep = 1;
    return transition(State.TELEGRAPH, nowMs);
  }

  private AiEvent checkBossEnrage(long nowMs) {
    if (profile.tier() != Tier.BOSS || maxHp <= 0.0) {
      return null;
    }
    double ratio = hp / maxHp;
    if (!enragePhase2Triggered && ratio <= profile.enrageHpThreshold()) {
      enragePhase2Triggered = true;
      return enterEnrage(2, "boss_enrage_p2", nowMs);
    }
    if (!enragePhase3Triggered && ratio <= 0.25) {
      enragePhase3Triggered = true;
      return enterEnrage(3, "boss_enrage_p3", nowMs);
    }
    return null;
  }

  private AiEvent enterEnrage(int nextPhase, String skillId, long nowMs) {
    phase = nextPhase;
    aoeTelegraph = false;
    interruptWindow = false;
    counterWindow = false;
    comboStep = 0;
    currentSkillId = skillId;
    return transition(State.ENRAGE, nowMs);
  }

  private AiEvent transition(State next, long nowMs) {
    State prev = this.state;
    this.state = next;
    this.stateEnteredMs = nowMs;
    if (next != State.ATTACK) {
      lastAttackInHitWindow = false;
    }
    if (next == State.DEAD) {
      aoeTelegraph = false;
      interruptWindow = false;
      counterWindow = false;
      returningHome = false;
      lastDamagedMs = NO_TIMESTAMP_MS;
      lastLeashDisengageMs = NO_TIMESTAMP_MS;
      currentSkillId = "";
      comboStep = 0;
      clearThreat();
    }
    return new AiEvent(
        serial, profile.tier(), prev, next, phase, comboStep,
        aoeTelegraph, interruptWindow, counterWindow, currentSkillId,
        posX, posZ, dirX, dirZ, nowMs);
  }

  private void moveToward(double dx, double dz, double speed, double dtSec) {
    double dist = Math.hypot(dx, dz);
    if (dist < 1e-4 || speed <= 0.0 || dtSec <= 0.0) {
      return;
    }
    double step = Math.min(dist, speed * dtSec);
    posX += (dx / dist) * step;
    posZ += (dz / dist) * step;
    face(dx, dz);
  }

  private void face(double dx, double dz) {
    double dist = Math.hypot(dx, dz);
    if (dist > 1e-4) {
      dirX = dx / dist;
      dirZ = dz / dist;
    }
  }

  public P12ConditionalS2cCodec.ActionSyncData toActionSyncData(int actionSerial, float nowSec) {
    return MonsterAiOutbox.snapshot(this, actionSerial, nowSec);
  }

  long stateEnteredMs() { return stateEnteredMs; }

  private boolean isInLeashCooldown(long nowMs) {
    return lastLeashDisengageMs > NO_TIMESTAMP_MS
        && (nowMs - lastLeashDisengageMs) <= LEASH_DISENGAGE_COOLDOWN_MS;
  }

  private boolean isTargetInEngageRange(long nowMs, double dist) {
    double homeDist = Math.hypot(posX - homeX, posZ - homeZ);
    double maxHomeLeash = profile.aggroRange() * MAX_HOME_LEASH_FACTOR;
    if (homeDist > maxHomeLeash) {
      return false;
    }
    boolean inDamagedPursuit = lastDamagedMs > NO_TIMESTAMP_MS
        && (nowMs - lastDamagedMs) <= DAMAGED_PURSUIT_GRACE_MS;
    return inDamagedPursuit || dist <= profile.aggroRange() * 1.4;
  }

  private AiEvent disengageToIdle(long nowMs, boolean leashBreak) {
    lastDamagedMs = NO_TIMESTAMP_MS;
    aoeTelegraph = false;
    interruptWindow = false;
    counterWindow = false;
    currentSkillId = "";
    comboStep = 0;
    clearThreat();
    returningHome = Math.hypot(posX - homeX, posZ - homeZ) > HOME_ARRIVAL_RADIUS;
    if (leashBreak) {
      lastLeashDisengageMs = nowMs;
    }
    return transition(State.IDLE, nowMs);
  }

  private void clampToHomeLeash(double maxHomeLeash, double currentHomeDist) {
    if (currentHomeDist <= 1e-4) {
      return;
    }
    double scale = maxHomeLeash / currentHomeDist;
    posX = homeX + (posX - homeX) * scale;
    posZ = homeZ + (posZ - homeZ) * scale;
  }

  private void stepReturnHome(double dtSec) {
    double homeDx = homeX - posX;
    double homeDz = homeZ - posZ;
    if (Math.hypot(homeDx, homeDz) <= HOME_ARRIVAL_RADIUS) {
      completeReturnHomeReset();
      return;
    }
    moveToward(homeDx, homeDz, profile.moveSpeed(), dtSec);
    if (Math.hypot(homeX - posX, homeZ - posZ) <= HOME_ARRIVAL_RADIUS) {
      completeReturnHomeReset();
    }
  }

  private void completeReturnHomeReset() {
    returningHome = false;
    if (state == State.IDLE || state == State.PATROL) {
      hp = maxHp;
      phase = 1;
      enragePhase2Triggered = false;
      enragePhase3Triggered = false;
      lastDamagedMs = NO_TIMESTAMP_MS;
      comboStep = 0;
      aoeTelegraph = false;
      interruptWindow = false;
      counterWindow = false;
      currentSkillId = "";
      clearThreat();
    }
  }

  void rebaseClock(long normalizedNowMs) {
    this.stateEnteredMs = normalizedNowMs;
    this.lastTickMs = normalizedNowMs;
    this.lastSkillMs = NO_TIMESTAMP_MS;
    this.lastDamagedMs = NO_TIMESTAMP_MS;
    this.lastLeashDisengageMs = NO_TIMESTAMP_MS;
  }

  public int serial() { return serial; }
  public Tier tier() { return profile.tier(); }
  public TierProfile profile() { return profile; }
  public State state() { return state; }
  public int phase() { return phase; }
  public int comboStep() { return comboStep; }
  public boolean isDead() { return state == State.DEAD; }
  public boolean isAoeTelegraph() { return aoeTelegraph; }
  public boolean isInterruptWindow() { return interruptWindow; }
  public boolean isCounterWindow() { return counterWindow; }
  public boolean isLastAttackInHitWindow() { return lastAttackInHitWindow; }
  public boolean isReturningHome() { return returningHome; }
  public String currentSkillId() { return currentSkillId; }
  public double posX() { return posX; }
  public double posZ() { return posZ; }
  public double dirX() { return dirX; }
  public double dirZ() { return dirZ; }
  public double hp() { return hp; }
  public double maxHp() { return maxHp; }
}
