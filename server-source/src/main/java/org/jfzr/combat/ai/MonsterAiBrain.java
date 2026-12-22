// 【模块职责】实现分级怪物 AI 有限状态机，区分普通、精英与领主战斗节奏。
// 【上游入口与下游输出】由 MonsterAiScheduler 周期驱动 tick，产出状态转换事件与 0x66DC 同步载荷。
// 【线程模型与不变量】单个 Brain 实例由所属调度器或房间锁串行访问；死亡态不可逆，血量钳制在 [0, maxHp]。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阶段阈值或前摇时长后须重跑 PhaseCCombatAiRegression。
package org.jfzr.combat.ai;

import java.util.Map;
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
  private static final double PATROL_RADIUS = 120.0;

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
  private long lastSkillMs = Long.MIN_VALUE / 4;
  private int phase = 1;
  private int comboStep;
  private int patrolStep;
  private boolean enragePhase2Triggered;
  private boolean enragePhase3Triggered;
  private boolean aoeTelegraph;
  private boolean interruptWindow;
  private boolean counterWindow;
  private String currentSkillId = "";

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
    if (!Double.isFinite(newMaxHp) || newMaxHp <= 0.0) {
      return;
    }
    this.maxHp = newMaxHp;
    this.hp = Math.clamp(Double.isFinite(newHp) ? newHp : 0.0, 0.0, newMaxHp);
    if (this.hp <= 0.0) {
      transition(State.DEAD, nowMs);
      return;
    }
    checkBossEnrage(nowMs);
  }

  public AiEvent applyDamage(double amount, long nowMs) {
    if (state == State.DEAD || !Double.isFinite(amount) || amount <= 0.0) {
      return null;
    }
    hp = Math.max(0.0, hp - amount);
    if (hp <= 0.0) {
      return transition(State.DEAD, nowMs);
    }
    AiEvent enrageEvent = checkBossEnrage(nowMs);
    if (enrageEvent != null) {
      return enrageEvent;
    }
    if (state == State.IDLE || state == State.PATROL) {
      return transition(State.AGGRO, nowMs);
    }
    return null;
  }

  public AiEvent tryInterrupt(long nowMs) {
    if (state == State.DEAD || !interruptWindow) {
      return null;
    }
    interruptWindow = false;
    aoeTelegraph = false;
    counterWindow = true;
    currentSkillId = "";
    comboStep = 0;
    return transition(State.RECOVER, nowMs);
  }

  public AiEvent tick(long nowMs, double targetX, double targetZ, boolean targetAlive) {
    if (state == State.DEAD) {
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
      case IDLE -> tickIdle(nowMs, elapsed, dist, hasTarget);
      case PATROL -> tickPatrol(nowMs, elapsed, dtSec, dist, hasTarget);
      case AGGRO -> tickAggro(nowMs, elapsed, hasTarget);
      case APPROACH -> tickApproach(nowMs, dtSec, dx, dz, dist, hasTarget);
      case TELEGRAPH -> tickTelegraph(nowMs, elapsed, dx, dz, dist, hasTarget);
      case ATTACK -> tickAttack(nowMs, elapsed, dist, hasTarget);
      case COMBO -> tickCombo(nowMs, elapsed, dx, dz, dist, hasTarget);
      case RECOVER -> tickRecover(nowMs, elapsed, hasTarget);
      case ENRAGE -> elapsed >= ENRAGE_HOLD_MS ? transition(State.APPROACH, nowMs) : null;
      case DEAD -> null;
    };
  }

  private AiEvent tickIdle(long nowMs, long elapsed, double dist, boolean hasTarget) {
    if (hasTarget && dist <= profile.aggroRange()) {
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
    if (hasTarget && dist <= profile.aggroRange()) {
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
      return transition(State.IDLE, nowMs);
    }
    if (elapsed >= AGGRO_HOLD_MS) {
      return transition(State.APPROACH, nowMs);
    }
    return null;
  }

  private AiEvent tickApproach(
      long nowMs, double dtSec, double dx, double dz, double dist, boolean hasTarget) {
    if (!hasTarget || dist > profile.aggroRange() * 1.4) {
      return transition(State.IDLE, nowMs);
    }
    face(dx, dz);
    if (profile.tier() != Tier.NORMAL && dist < profile.preferredRange() * 0.55) {
      moveToward(-dx, -dz, profile.moveSpeed() * 0.65, dtSec);
      return startTelegraph(nowMs);
    }
    if (dist <= profile.attackRange()) {
      return startTelegraph(nowMs);
    }
    moveToward(dx, dz, profile.moveSpeed(), dtSec);
    return null;
  }

  private AiEvent tickTelegraph(
      long nowMs, long elapsed, double dx, double dz, double dist, boolean hasTarget) {
    if (!hasTarget) {
      aoeTelegraph = false;
      interruptWindow = false;
      return transition(State.IDLE, nowMs);
    }
    face(dx, dz);
    long effectiveTelegraph = Math.max(300L, profile.telegraphMs() - (phase - 1) * 140L);
    if (elapsed < effectiveTelegraph) {
      return null;
    }
    interruptWindow = false;
    comboStep = Math.max(1, comboStep);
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
    return transition(hasTarget ? State.APPROACH : State.IDLE, nowMs);
  }

  private AiEvent startTelegraph(long nowMs) {
    boolean skillReady =
        profile.skillCooldownMs() > 0L && nowMs - lastSkillMs >= profile.skillCooldownMs();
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
      phase = 2;
      aoeTelegraph = false;
      interruptWindow = false;
      currentSkillId = "boss_enrage_p2";
      return transition(State.ENRAGE, nowMs);
    }
    if (!enragePhase3Triggered && ratio <= 0.25) {
      enragePhase3Triggered = true;
      phase = 3;
      aoeTelegraph = false;
      interruptWindow = false;
      currentSkillId = "boss_enrage_p3";
      return transition(State.ENRAGE, nowMs);
    }
    return null;
  }

  private AiEvent transition(State next, long nowMs) {
    State prev = this.state;
    this.state = next;
    this.stateEnteredMs = nowMs;
    if (next == State.DEAD) {
      aoeTelegraph = false;
      interruptWindow = false;
      counterWindow = false;
      currentSkillId = "";
      comboStep = 0;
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
    Map<String, String> params =
        currentSkillId.isEmpty()
            ? Map.of("AiState", state.name(), "Phase", Integer.toString(phase))
            : Map.of("AiState", state.name(), "Phase", Integer.toString(phase), "Skill", currentSkillId);
    short dx16 = (short) Math.round(Math.clamp(dirX, -1.0, 1.0) * 1000.0);
    short dz16 = (short) Math.round(Math.clamp(dirZ, -1.0, 1.0) * 1000.0);
    return new P12ConditionalS2cCodec.ActionSyncData(
        serial, actionSerial, state.ordinal() + 1, true, params,
        (float) posX, 0.0F, (float) posZ, dx16, dz16, dx16, dz16,
        nowSec, 0, Math.max(0, actionSerial - 1), 0.0F, false, 0, (short) 0, false);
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
  public String currentSkillId() { return currentSkillId; }
  public double posX() { return posX; }
  public double posZ() { return posZ; }
  public double dirX() { return dirX; }
  public double dirZ() { return dirZ; }
  public double hp() { return hp; }
  public double maxHp() { return maxHp; }
}
