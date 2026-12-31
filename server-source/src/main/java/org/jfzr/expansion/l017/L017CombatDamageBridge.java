/* 【模块职责】作为历史兼容的世界 Boss 战斗伤害桥接组件，串联单次风控校验、扣血、节流血量推送与结算通知；对外统一伤害接线请使用 L017WorldBossCombatPipeline。
 * 【上游入口与下游输出】接收战斗命中结算提交；只读调用 CombatConsistencyValidator、HitFeedbackValidator 与 WorldBossQueries。
 * 【线程模型与不变量】节流状态加锁同步；普攻强制走 100ms claimBasic 频控且非普攻 castId<=0 或 targetId<=0 一律 fail-closed 拒绝，所有时间显式传入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止信任客户端伤害值或绕过风控；修改后运行 L017LifecycleStateMachineTest 与 L017CombatPipelineEndToEndTest 验证。
 */

package org.jfzr.expansion.l017;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017CombatDamageBridge {
  public record DamageSubmission(
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      double damageCeiling,
      long castId,
      int segment,
      int targetId,
      boolean basicAttack,
      Instant now) {
    public DamageSubmission {
      Objects.requireNonNull(now, "now");
    }
  }

  public record SharedHpSnapshot(
      long instanceId,
      int bossIndex,
      int bossLevel,
      long currentHp,
      long maxHp,
      double remainingPercent,
      L017EnragePhaseTracker.EnragePhase enragePhase,
      L017WorldBossLifecycleEngine.LifecycleState state,
      boolean forcedByPhaseOrSettlement,
      Instant pushedAt) {}

  public record BridgeResult(
      boolean accepted,
      String reason,
      Signal riskSignal,
      WorldBossService.DamageResult damageResult,
      List<L017EnragePhaseTracker.PhaseTransitionEvent> phaseTransitions,
      boolean hpSnapshotPushed,
      L017WorldBossLifecycleEngine.SettlementEvent settlement) {
    public BridgeResult {
      phaseTransitions = phaseTransitions == null ? List.of() : List.copyOf(phaseTransitions);
    }
  }

  private final L017WorldBossLifecycleEngine engine;
  private final HitFeedbackValidator hitValidator;
  private final Consumer<SharedHpSnapshot> hpSnapshotListener;
  private final Consumer<L017EnragePhaseTracker.PhaseTransitionEvent> phaseListener;
  private final Consumer<L017WorldBossLifecycleEngine.SettlementEvent> settlementListener;

  private long lastPushedInstanceId = -1L;
  private Instant lastPushAt;

  public L017CombatDamageBridge(
      L017WorldBossLifecycleEngine engine,
      HitFeedbackValidator hitValidator,
      Consumer<SharedHpSnapshot> hpSnapshotListener,
      Consumer<L017EnragePhaseTracker.PhaseTransitionEvent> phaseListener,
      Consumer<L017WorldBossLifecycleEngine.SettlementEvent> settlementListener) {
    this.engine = Objects.requireNonNull(engine, "engine");
    this.hitValidator = hitValidator == null ? new HitFeedbackValidator() : hitValidator;
    this.hpSnapshotListener = hpSnapshotListener;
    this.phaseListener = phaseListener;
    this.settlementListener = settlementListener;
  }

  public synchronized BridgeResult submitDamage(DamageSubmission submission) throws SQLException {
    Objects.requireNonNull(submission, "submission");
    if (submission.characterId() <= 0L || submission.rawDamage() <= 0L) {
      return rejected("invalid_damage_input", Signal.OK);
    }
    Signal riskSignal =
        CombatConsistencyValidator.damage(submission.rawDamage(), submission.damageCeiling());
    if (!riskSignal.allowedEvent()) {
      return rejected("risk_damage_rejected", riskSignal);
    }
    if (!claimHitFeedback(submission)) {
      return rejected("duplicate_hit_feedback", Signal.OK);
    }
    return applyValidatedDamage(submission, riskSignal);
  }

  private BridgeResult applyValidatedDamage(DamageSubmission sub, Signal riskSignal)
      throws SQLException {
    Optional<WorldBossService.BossInstance> optInst = engine.activeInstance();
    if (engine.state() != L017WorldBossLifecycleEngine.LifecycleState.ACTIVE || optInst.isEmpty()) {
      String reason = "not_active_" + engine.state().name().toLowerCase(Locale.ROOT);
      return rejected(reason, riskSignal);
    }
    WorldBossService.BossInstance inst = optInst.get();
    Instant windowEnd = Instant.ofEpochSecond(inst.windowEndEpoch());
    if (!sub.now().isBefore(windowEnd)) {
      return handleTimeoutEscape(sub, inst, riskSignal);
    }
    WorldBossService.DamageResult dmg =
        WorldBossQueries.recordDamage(
            engine.database(),
            inst.instanceId(),
            sub.characterId(),
            sub.playerName(),
            sub.guildId(),
            sub.classType(),
            sub.rawDamage(),
            sub.now());
    if (!dmg.applied()) {
      return handleUnappliedDamage(sub, inst, dmg, riskSignal);
    }
    return finalizeAppliedDamage(sub, inst, dmg, riskSignal);
  }

  private BridgeResult finalizeAppliedDamage(
      DamageSubmission sub,
      WorldBossService.BossInstance inst,
      WorldBossService.DamageResult dmg,
      Signal riskSignal)
      throws SQLException {
    List<L017EnragePhaseTracker.PhaseTransitionEvent> transitions =
        engine.enrageTracker().evaluate(inst.instanceId(), dmg.remainingHp(), inst.maxHp(), sub.now());
    emitPhaseTransitions(transitions);
    Optional<L017WorldBossLifecycleEngine.SettlementEvent> settlement =
        engine.syncAfterDamage(dmg, sub.characterId(), sub.playerName(), sub.now());
    boolean forced = !transitions.isEmpty() || dmg.killedNow() || settlement.isPresent();
    boolean pushed = maybePushSnapshot(inst, dmg.remainingHp(), engine.state(), forced, sub.now());
    if (settlement.isPresent() && settlementListener != null) {
      settlementListener.accept(settlement.get());
    }
    return new BridgeResult(
        true, dmg.reason(), riskSignal, dmg, transitions, pushed, settlement.orElse(null));
  }

  private BridgeResult handleTimeoutEscape(
      DamageSubmission sub, WorldBossService.BossInstance inst, Signal riskSignal)
      throws SQLException {
    engine.tick(sub.now());
    WorldBossService.BossInstance frozen = engine.activeInstance().orElse(inst);
    L017WorldBossLifecycleEngine.SettlementEvent escapeEvent =
        new L017WorldBossLifecycleEngine.SettlementEvent(
            frozen.instanceId(),
            L017WorldBossLifecycleEngine.LifecycleState.ESCAPED,
            false,
            frozen.currentHp(),
            frozen.maxHp(),
            0L,
            "",
            sub.now());
    boolean pushed =
        maybePushSnapshot(
            frozen, frozen.currentHp(), L017WorldBossLifecycleEngine.LifecycleState.ESCAPED, true, sub.now());
    if (settlementListener != null) {
      settlementListener.accept(escapeEvent);
    }
    return new BridgeResult(
        false, "boss_escaped", riskSignal, null, List.of(), pushed, escapeEvent);
  }

  private BridgeResult handleUnappliedDamage(
      DamageSubmission sub,
      WorldBossService.BossInstance inst,
      WorldBossService.DamageResult dmg,
      Signal riskSignal)
      throws SQLException {
    Optional<L017WorldBossLifecycleEngine.SettlementEvent> settlement =
        engine.syncAfterDamage(dmg, sub.characterId(), sub.playerName(), sub.now());
    boolean pushed = false;
    if (settlement.isPresent()) {
      pushed = maybePushSnapshot(inst, dmg.remainingHp(), engine.state(), true, sub.now());
      if (settlementListener != null) {
        settlementListener.accept(settlement.get());
      }
    }
    return new BridgeResult(
        false, dmg.reason(), riskSignal, dmg, List.of(), pushed, settlement.orElse(null));
  }

  private boolean maybePushSnapshot(
      WorldBossService.BossInstance inst,
      long remainingHp,
      L017WorldBossLifecycleEngine.LifecycleState state,
      boolean forced,
      Instant now) {
    if (lastPushedInstanceId != inst.instanceId()) {
      lastPushedInstanceId = inst.instanceId();
      lastPushAt = null;
    }
    int intervalSec = Math.max(1, engine.catalog().updateInterval());
    boolean intervalElapsed =
        lastPushAt == null || !now.isBefore(lastPushAt.plusSeconds(intervalSec));
    if (!forced && !intervalElapsed) {
      return false;
    }
    lastPushAt = now;
    if (hpSnapshotListener != null) {
      double pct = L017EnragePhaseTracker.computeRemainingPercent(remainingHp, inst.maxHp());
      hpSnapshotListener.accept(
          new SharedHpSnapshot(
              inst.instanceId(),
              inst.bossIndex(),
              inst.bossLevel(),
              remainingHp,
              inst.maxHp(),
              pct,
              engine.enrageTracker().currentPhase(),
              state,
              forced,
              now));
    }
    return true;
  }

  private boolean claimHitFeedback(DamageSubmission sub) {
    if (sub.targetId() <= 0) {
      return false;
    }
    long nowNanos = toDeterministicNanos(sub.now());
    if (sub.basicAttack()) {
      return hitValidator.claimBasic(sub.targetId(), nowNanos);
    }
    if (sub.castId() <= 0L || sub.segment() < 0) {
      return false;
    }
    return hitValidator.claim(
        sub.castId(), sub.segment(), sub.targetId(), nowNanos, false);
  }

  private void emitPhaseTransitions(List<L017EnragePhaseTracker.PhaseTransitionEvent> events) {
    if (phaseListener == null) {
      return;
    }
    for (L017EnragePhaseTracker.PhaseTransitionEvent event : events) {
      phaseListener.accept(event);
    }
  }

  private static long toDeterministicNanos(Instant now) {
    return now.getEpochSecond() * 1_000_000_000L + now.getNano();
  }

  private static BridgeResult rejected(String reason, Signal riskSignal) {
    return new BridgeResult(false, reason, riskSignal, null, List.of(), false, null);
  }
}
