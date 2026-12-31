// 【模块职责】串联单击封顶、命中频率去重与 5 秒滑动窗口 DPS 限流的世界 Boss 伤害风控网关（对外统一接线请使用 L017WorldBossCombatPipeline）。
// 【上游入口与下游输出】供 L017WorldBossCombatPipeline 通过 evaluate 执行前置风控；历史直写入口 guardAndRecordDamage 仅保留向后兼容。
// 【线程模型与不变量】按角色隔离命中与 DPS 状态，统计与审计有界同步；缺失属性或非有限数值一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止绕过校验直接扣血或吞错放行；修改后运行 build.py、L017AntiOneShotTest 与 L017CombatPipelineEndToEndTest。

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.data.Database;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017WorldBossDamageGuard {
  public static final double DEFAULT_MAX_SINGLE_HIT_RATIO = 0.25;
  private static final int MAX_RECENT_VIOLATORS = 64;
  private static final int MAX_RECENT_AUDITS = 128;

  public enum DecisionCode {
    ALLOWED,
    REJECTED_INVALID_INPUT,
    REJECTED_BOSS_UNAVAILABLE,
    REJECTED_SINGLE_HIT_CAP,
    REJECTED_HIT_RATE_OR_REPLAY,
    REJECTED_DPS_WINDOW_CAP
  }

  public record HitIdentity(boolean basic, long castId, int segment, int targetId) {
    public static HitIdentity basicHit(int targetId) {
      return new HitIdentity(true, 0L, 0, targetId);
    }

    public static HitIdentity skillHit(long castId, int segment, int targetId) {
      return new HitIdentity(false, castId, segment, targetId);
    }
  }

  public record AttackContext(
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      DamageFormulaEngine.Actor attacker,
      DamageFormulaEngine.Actor bossActor,
      DamageFormulaEngine.Attack attack,
      double externalMultiplier,
      double authoritativeMaxDps,
      long rawDamage,
      Instant attackTime,
      long hitTimestampNanos,
      HitIdentity hitIdentity) {}

  public record AuditEvent(
      Instant occurredAt,
      long instanceId,
      long characterId,
      DecisionCode decision,
      long rawDamage,
      double allowedLimit,
      String detail) {}

  public record GuardResult(
      boolean allowed,
      DecisionCode code,
      double singleHitCeiling,
      long windowDamageAfter,
      long windowBudget,
      WorldBossService.DamageResult damageResult,
      AuditEvent auditEvent) {}

  public record GuardStatsSnapshot(
      long totalChecked,
      long totalAllowed,
      long totalRejected,
      Map<DecisionCode, Long> rejectedByReason,
      List<Long> recentViolatorCharacterIds,
      List<AuditEvent> recentAuditEvents) {
    public GuardStatsSnapshot {
      rejectedByReason = Map.copyOf(rejectedByReason);
      recentViolatorCharacterIds = List.copyOf(recentViolatorCharacterIds);
      recentAuditEvents = List.copyOf(recentAuditEvents);
    }
  }

  private final DamageFormulaEngine formulaEngine;
  private final double maxSingleHitRatio;
  private final L017DpsWindowTracker dpsTracker;
  private final ConcurrentHashMap<Long, HitFeedbackValidator> hitValidators =
      new ConcurrentHashMap<>();
  private final AtomicLong totalChecked = new AtomicLong();
  private final AtomicLong totalAllowed = new AtomicLong();
  private final AtomicLong totalRejected = new AtomicLong();
  private final EnumMap<DecisionCode, AtomicLong> rejectedCounts =
      new EnumMap<>(DecisionCode.class);
  private final Object auditLock = new Object();
  private final Deque<Long> recentViolators = new ArrayDeque<>();
  private final Deque<AuditEvent> recentAudits = new ArrayDeque<>();

  public L017WorldBossDamageGuard(DamageFormulaEngine formulaEngine) {
    this(formulaEngine, DEFAULT_MAX_SINGLE_HIT_RATIO, new L017DpsWindowTracker());
  }

  public L017WorldBossDamageGuard(
      DamageFormulaEngine formulaEngine,
      double maxSingleHitRatio,
      L017DpsWindowTracker dpsTracker) {
    this.formulaEngine = Objects.requireNonNull(formulaEngine, "formulaEngine");
    if (!Double.isFinite(maxSingleHitRatio) || maxSingleHitRatio <= 0.0 || maxSingleHitRatio > 1.0) {
      throw new IllegalArgumentException("maxSingleHitRatio must be in (0, 1]");
    }
    this.maxSingleHitRatio = maxSingleHitRatio;
    this.dpsTracker = Objects.requireNonNull(dpsTracker, "dpsTracker");
    for (DecisionCode code : DecisionCode.values()) {
      rejectedCounts.put(code, new AtomicLong());
    }
  }

  public GuardResult guardAndRecordDamage(Database db, AttackContext ctx) throws SQLException {
    if (db == null) {
      return reject(ctx, DecisionCode.REJECTED_INVALID_INPUT, 0.0, 0L, 0L, "missing_database");
    }
    String invalidReason = validateContext(ctx);
    if (invalidReason != null) {
      return reject(ctx, DecisionCode.REJECTED_INVALID_INPUT, 0.0, 0L, 0L, invalidReason);
    }
    Optional<WorldBossService.BossInstance> opt = loadBossReadOnly(db, ctx.instanceId());
    if (opt.isEmpty() || !opt.get().activeAt(ctx.attackTime())) {
      return reject(ctx, DecisionCode.REJECTED_BOSS_UNAVAILABLE, 0.0, 0L, 0L, "boss_not_active");
    }
    GuardResult eval = evaluateValidated(ctx, opt.get().maxHp());
    if (!eval.allowed()) {
      return eval;
    }
    WorldBossService.DamageResult applied = WorldBossService.recordDamage(
        db,
        ctx.instanceId(),
        ctx.characterId(),
        ctx.playerName(),
        ctx.guildId(),
        ctx.classType(),
        ctx.rawDamage(),
        ctx.attackTime());
    return new GuardResult(
        applied.applied(),
        eval.code(),
        eval.singleHitCeiling(),
        eval.windowDamageAfter(),
        eval.windowBudget(),
        applied,
        eval.auditEvent());
  }

  public GuardResult evaluate(AttackContext ctx, long bossMaxHp) {
    String invalidReason = validateContext(ctx);
    if (invalidReason != null) {
      return reject(ctx, DecisionCode.REJECTED_INVALID_INPUT, 0.0, 0L, 0L, invalidReason);
    }
    if (bossMaxHp <= 0L) {
      return reject(ctx, DecisionCode.REJECTED_INVALID_INPUT, 0.0, 0L, 0L, "invalid_boss_max_hp");
    }
    return evaluateValidated(ctx, bossMaxHp);
  }

  public GuardStatsSnapshot snapshot() {
    EnumMap<DecisionCode, Long> byReason = new EnumMap<>(DecisionCode.class);
    for (Map.Entry<DecisionCode, AtomicLong> entry : rejectedCounts.entrySet()) {
      if (entry.getKey() != DecisionCode.ALLOWED) {
        byReason.put(entry.getKey(), entry.getValue().get());
      }
    }
    synchronized (auditLock) {
      return new GuardStatsSnapshot(
          totalChecked.get(),
          totalAllowed.get(),
          totalRejected.get(),
          byReason,
          List.copyOf(recentViolators),
          List.copyOf(recentAudits));
    }
  }

  public void resetCharacter(long characterId) {
    hitValidators.remove(characterId);
    dpsTracker.resetCharacter(characterId);
  }

  private GuardResult evaluateValidated(AttackContext ctx, long bossMaxHp) {
    double formulaCeiling;
    try {
      formulaCeiling = CombatConsistencyValidator.ceiling(
          formulaEngine, ctx.attacker(), ctx.bossActor(), ctx.attack(), ctx.externalMultiplier());
    } catch (IllegalArgumentException | ArithmeticException ex) {
      return reject(
          ctx, DecisionCode.REJECTED_INVALID_INPUT, 0.0, 0L, 0L, "ceiling_error:" + ex.getMessage());
    }
    if (!Double.isFinite(formulaCeiling) || formulaCeiling <= 0.0) {
      return reject(ctx, DecisionCode.REJECTED_INVALID_INPUT, 0.0, 0L, 0L, "non_positive_ceiling");
    }
    double bossRatioCap = bossMaxHp * maxSingleHitRatio;
    double effectiveCap = Math.min(formulaCeiling, bossRatioCap);
    Signal signal = CombatConsistencyValidator.damage(ctx.rawDamage(), effectiveCap);
    if (!signal.allowedEvent() || ctx.rawDamage() > bossRatioCap) {
      String detail = "single_hit_cap:raw=" + ctx.rawDamage() + ",cap=" + effectiveCap;
      return reject(ctx, DecisionCode.REJECTED_SINGLE_HIT_CAP, effectiveCap, 0L, 0L, detail);
    }
    if (!claimHitIdentity(ctx)) {
      String detail = ctx.hitIdentity().basic() ? "basic_rate_limit" : "skill_segment_replay";
      return reject(ctx, DecisionCode.REJECTED_HIT_RATE_OR_REPLAY, effectiveCap, 0L, 0L, detail);
    }
    L017DpsWindowTracker.WindowCheckResult win = dpsTracker.tryConsume(
        ctx.characterId(), ctx.rawDamage(), ctx.authoritativeMaxDps(), ctx.hitTimestampNanos());
    if (!win.allowed()) {
      DecisionCode code = win.invalidInput()
          ? DecisionCode.REJECTED_INVALID_INPUT
          : DecisionCode.REJECTED_DPS_WINDOW_CAP;
      String detail = "dps_window:projected=" + win.projectedWindowDamage()
          + ",budget=" + win.windowBudget();
      return reject(ctx, code, win.windowBudget(), win.currentWindowDamage(), win.windowBudget(), detail);
    }
    totalChecked.incrementAndGet();
    totalAllowed.incrementAndGet();
    return new GuardResult(
        true, DecisionCode.ALLOWED, effectiveCap, win.projectedWindowDamage(), win.windowBudget(), null, null);
  }

  private boolean claimHitIdentity(AttackContext ctx) {
    HitFeedbackValidator validator = hitValidators.computeIfAbsent(
        ctx.characterId(), ignored -> new HitFeedbackValidator());
    HitIdentity hit = ctx.hitIdentity();
    if (hit.basic()) {
      return validator.claimBasic(hit.targetId(), ctx.hitTimestampNanos());
    }
    return validator.claim(hit.castId(), hit.segment(), hit.targetId(), ctx.hitTimestampNanos());
  }

  private static Optional<WorldBossService.BossInstance> loadBossReadOnly(
      Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.findById(conn, instanceId);
    }
  }

  private static String validateContext(AttackContext ctx) {
    if (ctx == null || ctx.attacker() == null || ctx.bossActor() == null
        || ctx.attack() == null || ctx.attackTime() == null || ctx.hitIdentity() == null) {
      return "null_context_field";
    }
    if (ctx.instanceId() <= 0L || ctx.characterId() <= 0L
        || ctx.rawDamage() <= 0L || ctx.hitTimestampNanos() < 0L) {
      return "non_positive_identifier_or_damage";
    }
    if (!Double.isFinite(ctx.externalMultiplier()) || ctx.externalMultiplier() <= 0.0
        || !Double.isFinite(ctx.authoritativeMaxDps()) || ctx.authoritativeMaxDps() <= 0.0) {
      return "invalid_multiplier_or_dps";
    }
    if (!ctx.attacker().player() || ctx.bossActor().player()) {
      return "invalid_actor_roles";
    }
    return validateActorStats(ctx.attacker(), ctx.bossActor(), ctx.hitIdentity());
  }

  private static String validateActorStats(
      DamageFormulaEngine.Actor attacker,
      DamageFormulaEngine.Actor bossActor,
      HitIdentity hit) {
    Double power = attacker.stats().get("AttackPower");
    if (power == null || !Double.isFinite(power) || power <= 0.0) {
      return "missing_or_invalid_attack_power";
    }
    if (!allStatsNonNegativeFinite(attacker.stats()) || !allStatsNonNegativeFinite(bossActor.stats())) {
      return "invalid_stat_value";
    }
    if (hit.targetId() <= 0 || (!hit.basic() && (hit.castId() <= 0L || hit.segment() < 0))) {
      return "invalid_hit_identity";
    }
    return null;
  }

  private static boolean allStatsNonNegativeFinite(Map<String, Double> stats) {
    for (Double value : stats.values()) {
      if (value == null || !Double.isFinite(value) || value < 0.0) {
        return false;
      }
    }
    return true;
  }

  private GuardResult reject(
      AttackContext ctx,
      DecisionCode code,
      double allowedLimit,
      long windowDamage,
      long windowBudget,
      String detail) {
    totalChecked.incrementAndGet();
    totalRejected.incrementAndGet();
    rejectedCounts.get(code).incrementAndGet();
    Instant when = ctx != null && ctx.attackTime() != null ? ctx.attackTime() : Instant.EPOCH;
    long instanceId = ctx != null ? ctx.instanceId() : 0L;
    long characterId = ctx != null ? ctx.characterId() : 0L;
    long rawDamage = ctx != null ? ctx.rawDamage() : 0L;
    AuditEvent event = new AuditEvent(when, instanceId, characterId, code, rawDamage, allowedLimit, detail);
    recordAudit(characterId, event);
    return new GuardResult(false, code, allowedLimit, windowDamage, windowBudget, null, event);
  }

  private void recordAudit(long characterId, AuditEvent event) {
    synchronized (auditLock) {
      if (characterId > 0L) {
        if (recentViolators.size() >= MAX_RECENT_VIOLATORS) {
          recentViolators.removeFirst();
        }
        recentViolators.addLast(characterId);
      }
      if (recentAudits.size() >= MAX_RECENT_AUDITS) {
        recentAudits.removeFirst();
      }
      recentAudits.addLast(event);
    }
  }
}
