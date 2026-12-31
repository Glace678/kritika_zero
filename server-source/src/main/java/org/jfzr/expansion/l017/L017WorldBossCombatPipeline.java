/* 【模块职责】作为 L017 世界 Boss 唯一权威战斗伤害流水线门面，统一编排风控、CAS 尾刀仲裁、狂暴广播与终态排位快照冻结。
 * 【上游入口与下游输出】接收世界 Boss 心跳与战斗命中提交；串联 DamageGuard、AtomicFinisherArbiter、LifecycleEngine 与 RankSnapshotStore。
 * 【线程模型与不变量】submitDamage 允许并发进入风控与 CAS 尾刀仲裁，仅对血量推送节流加锁；拒绝伤害零落库，终态快照幂等冻结。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁跳过 DamageGuard.evaluate 或绕过 CAS 仲裁直写库；修改后运行 L017CombatPipelineEndToEndTest。
 */

package org.jfzr.expansion.l017;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.expansion.l017.L017AtomicFinisherArbiter.CombatArbitrationResult;
import org.jfzr.expansion.l017.L017CombatDamageBridge.SharedHpSnapshot;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter_PR901.GuildContribution;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter_PR901.PlayerContribution;
import org.jfzr.expansion.l017.L017EnragePhaseTracker.PhaseTransitionEvent;
import org.jfzr.expansion.l017.L017RankSnapshotStore.FreezeResult;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.AttackContext;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.GuardResult;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.HitIdentity;
import org.jfzr.expansion.l017.L017WorldBossLifecycleEngine.LifecycleSnapshot;
import org.jfzr.expansion.l017.L017WorldBossLifecycleEngine.LifecycleState;
import org.jfzr.expansion.l017.L017WorldBossLifecycleEngine.SettlementEvent;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017WorldBossCombatPipeline {
  public record DamageRequest(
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

  public record PipelineResult(
      boolean accepted,
      String reason,
      GuardResult guardResult,
      CombatArbitrationResult arbitrationResult,
      List<PhaseTransitionEvent> phaseTransitions,
      boolean hpSnapshotPushed,
      SettlementEvent settlement,
      FreezeResult freezeResult) {
    public PipelineResult {
      phaseTransitions = phaseTransitions == null ? List.of() : List.copyOf(phaseTransitions);
    }
  }

  private final L017WorldBossLifecycleEngine lifecycleEngine;
  private final L017WorldBossDamageGuard damageGuard;
  private final L017AtomicFinisherArbiter finisherArbiter;
  private final L017AntiLeechEligibilityGate antiLeechGate;
  private final Consumer<SharedHpSnapshot> hpSnapshotListener;
  private final Consumer<PhaseTransitionEvent> phaseListener;
  private final Consumer<SettlementEvent> settlementListener;

  private final Object hpPushLock = new Object();
  private final AtomicLong settledNotifiedInstanceId = new AtomicLong(-1L);
  private long lastPushedInstanceId = -1L;
  private Instant lastPushAt;

  public L017WorldBossCombatPipeline(
      L017WorldBossLifecycleEngine lifecycleEngine,
      L017WorldBossDamageGuard damageGuard,
      L017AtomicFinisherArbiter finisherArbiter,
      Consumer<SharedHpSnapshot> hpSnapshotListener,
      Consumer<PhaseTransitionEvent> phaseListener,
      Consumer<SettlementEvent> settlementListener) {
    this(
        lifecycleEngine,
        damageGuard,
        finisherArbiter,
        L017AntiLeechEligibilityGate.DEFAULT,
        hpSnapshotListener,
        phaseListener,
        settlementListener);
  }

  public L017WorldBossCombatPipeline(
      L017WorldBossLifecycleEngine lifecycleEngine,
      L017WorldBossDamageGuard damageGuard,
      L017AtomicFinisherArbiter finisherArbiter,
      L017AntiLeechEligibilityGate antiLeechGate,
      Consumer<SharedHpSnapshot> hpSnapshotListener,
      Consumer<PhaseTransitionEvent> phaseListener,
      Consumer<SettlementEvent> settlementListener) {
    this.lifecycleEngine = Objects.requireNonNull(lifecycleEngine, "lifecycleEngine");
    this.damageGuard = Objects.requireNonNull(damageGuard, "damageGuard");
    this.finisherArbiter = Objects.requireNonNull(finisherArbiter, "finisherArbiter");
    this.antiLeechGate = antiLeechGate == null ? L017AntiLeechEligibilityGate.DEFAULT : antiLeechGate;
    this.hpSnapshotListener = hpSnapshotListener;
    this.phaseListener = phaseListener;
    this.settlementListener = settlementListener;
  }

  public LifecycleSnapshot tick(Instant now) throws SQLException {
    return tick(now, 1);
  }

  public LifecycleSnapshot tick(Instant now, int onlineParticipants) throws SQLException {
    LifecycleSnapshot snapshot = lifecycleEngine.tick(now, onlineParticipants);
    if (isTerminal(snapshot.state()) && snapshot.instanceId() > 0L) {
      Optional<WorldBossService.BossInstance> optInst = lifecycleEngine.activeInstance();
      if (optInst.isPresent()) {
        freezeTerminalSnapshot(optInst.get(), optInst.get().finishCharacterId(), now);
      }
    }
    return snapshot;
  }

  public PipelineResult submitDamage(DamageRequest request) throws SQLException {
    if (request == null || request.attackTime() == null) {
      return rejected("invalid_request", null, null);
    }
    LifecycleState currentState = lifecycleEngine.state();
    Optional<WorldBossService.BossInstance> optInst = lifecycleEngine.activeInstance();
    if (currentState != LifecycleState.ACTIVE || optInst.isEmpty()) {
      String reason = "not_active_" + currentState.name().toLowerCase(Locale.ROOT);
      return rejected(reason, null, null);
    }
    WorldBossService.BossInstance inst = optInst.get();
    Instant windowEnd = Instant.ofEpochSecond(inst.windowEndEpoch());
    if (!request.attackTime().isBefore(windowEnd)) {
      return handleTimeoutEscape(inst, request.attackTime());
    }
    AttackContext ctx = toAttackContext(inst.instanceId(), request);
    GuardResult guardResult = damageGuard.evaluate(ctx, inst.maxHp());
    if (!guardResult.allowed()) {
      return rejected(guardResult.code().name(), guardResult, null);
    }
    CombatArbitrationResult arbResult =
        finisherArbiter.recordDamageAndArbitrate(
            lifecycleEngine.database(),
            inst.instanceId(),
            request.characterId(),
            request.playerName(),
            request.guildId(),
            request.classType(),
            request.rawDamage(),
            request.attackTime());
    if (!arbResult.applied()) {
      return handleUnappliedArbitration(request, inst, guardResult, arbResult);
    }
    return finalizeAppliedDamage(request, inst, guardResult, arbResult);
  }

  public L017WorldBossLifecycleEngine lifecycleEngine() {
    return lifecycleEngine;
  }

  public L017WorldBossDamageGuard damageGuard() {
    return damageGuard;
  }

  public L017AtomicFinisherArbiter finisherArbiter() {
    return finisherArbiter;
  }

  public L017AntiLeechEligibilityGate antiLeechGate() {
    return antiLeechGate;
  }

  private PipelineResult finalizeAppliedDamage(
      DamageRequest req,
      WorldBossService.BossInstance inst,
      GuardResult guardResult,
      CombatArbitrationResult arbResult)
      throws SQLException {
    List<PhaseTransitionEvent> transitions =
        lifecycleEngine
            .enrageTracker()
            .evaluate(inst.instanceId(), arbResult.remainingHp(), inst.maxHp(), req.attackTime());
    emitPhaseTransitions(transitions);
    WorldBossService.DamageResult dmgView = toDamageResult(arbResult);
    Optional<SettlementEvent> settlement =
        lifecycleEngine.syncAfterDamage(dmgView, req.characterId(), req.playerName(), req.attackTime());
    FreezeResult freezeResult = null;
    if (arbResult.killedNow() || isTerminal(lifecycleEngine.state())) {
      long finishCid = resolveFinishCharacterId(arbResult);
      freezeResult = freezeTerminalSnapshot(inst, finishCid, req.attackTime());
    }
    boolean forced = !transitions.isEmpty() || arbResult.killedNow() || settlement.isPresent();
    boolean pushed =
        maybePushSnapshot(inst, arbResult.remainingHp(), lifecycleEngine.state(), forced, req.attackTime());
    notifySettlementOnce(settlement.orElse(null));
    return new PipelineResult(
        true,
        arbResult.reason(),
        guardResult,
        arbResult,
        transitions,
        pushed,
        settlement.orElse(null),
        freezeResult);
  }

  private PipelineResult handleUnappliedArbitration(
      DamageRequest req,
      WorldBossService.BossInstance inst,
      GuardResult guardResult,
      CombatArbitrationResult arbResult)
      throws SQLException {
    Optional<SettlementEvent> settlement =
        lifecycleEngine.syncAfterDamage(
            toDamageResult(arbResult), req.characterId(), req.playerName(), req.attackTime());
    FreezeResult freezeResult = null;
    if ("KILLED".equals(arbResult.status())
        || "EXPIRED".equals(arbResult.status())
        || isTerminal(lifecycleEngine.state())) {
      long finishCid = resolveFinishCharacterId(arbResult);
      freezeResult = freezeTerminalSnapshot(inst, finishCid, req.attackTime());
    }
    boolean pushed = false;
    if (settlement.isPresent()) {
      pushed =
          maybePushSnapshot(inst, arbResult.remainingHp(), lifecycleEngine.state(), true, req.attackTime());
      notifySettlementOnce(settlement.get());
    }
    return new PipelineResult(
        false,
        arbResult.reason(),
        guardResult,
        arbResult,
        List.of(),
        pushed,
        settlement.orElse(null),
        freezeResult);
  }

  private PipelineResult handleTimeoutEscape(WorldBossService.BossInstance inst, Instant now)
      throws SQLException {
    lifecycleEngine.tick(now);
    WorldBossService.BossInstance frozen = lifecycleEngine.activeInstance().orElse(inst);
    FreezeResult freezeResult = freezeTerminalSnapshot(frozen, 0L, now);
    SettlementEvent escapeEvent =
        new SettlementEvent(
            frozen.instanceId(),
            LifecycleState.ESCAPED,
            false,
            frozen.currentHp(),
            frozen.maxHp(),
            0L,
            "",
            now);
    boolean firstEscape = notifySettlementOnce(escapeEvent);
    boolean pushed = false;
    if (firstEscape) {
      pushed = maybePushSnapshot(frozen, frozen.currentHp(), LifecycleState.ESCAPED, true, now);
    }
    return new PipelineResult(
        false,
        "boss_escaped",
        null,
        null,
        List.of(),
        pushed,
        firstEscape ? escapeEvent : null,
        freezeResult);
  }

  private FreezeResult freezeTerminalSnapshot(
      WorldBossService.BossInstance inst, long finishCharacterId, Instant now)
      throws SQLException {
    L017EffectiveContributionFilter_PR901 filter =
        buildAntiLeechFilter(antiLeechGate, inst.maxHp(), finishCharacterId);
    return L017RankSnapshotStore.freezeSnapshot(
        lifecycleEngine.database(), inst.instanceId(), filter, now);
  }

  public static L017EffectiveContributionFilter_PR901 buildAntiLeechFilter(
      L017AntiLeechEligibilityGate gate, long maxHp, long finishCharacterId) {
    L017AntiLeechEligibilityGate activeGate =
        gate == null ? L017AntiLeechEligibilityGate.DEFAULT : gate;
    long minReq = Math.max(1L, activeGate.requiredDamage(maxHp));
    return L017EffectiveContributionFilter_PR901.of(
        minReq,
        minReq,
        candidate -> isPlayerEligible(activeGate, maxHp, finishCharacterId, candidate),
        candidate -> isGuildEligible(minReq, candidate));
  }

  private static boolean isPlayerEligible(
      L017AntiLeechEligibilityGate gate,
      long maxHp,
      long finishCharacterId,
      PlayerContribution candidate) {
    boolean isFinisher = finishCharacterId > 0L && candidate.characterId() == finishCharacterId;
    return gate.evaluate(maxHp, candidate.totalDamage(), candidate.hitCount(), isFinisher)
        .eligible();
  }

  private static boolean isGuildEligible(long minReq, GuildContribution candidate) {
    return candidate.memberCount() > 0 && candidate.totalDamage() >= minReq;
  }

  private boolean maybePushSnapshot(
      WorldBossService.BossInstance inst,
      long remainingHp,
      LifecycleState state,
      boolean forced,
      Instant now) {
    synchronized (hpPushLock) {
      if (lastPushedInstanceId != inst.instanceId()) {
        lastPushedInstanceId = inst.instanceId();
        lastPushAt = null;
      }
      int intervalSec = Math.max(1, lifecycleEngine.catalog().updateInterval());
      boolean intervalElapsed =
          lastPushAt == null || !now.isBefore(lastPushAt.plusSeconds(intervalSec));
      if (!forced && !intervalElapsed) {
        return false;
      }
      lastPushAt = now;
    }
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
              lifecycleEngine.enrageTracker().currentPhase(),
              state,
              forced,
              now));
    }
    return true;
  }

  private boolean notifySettlementOnce(SettlementEvent event) {
    if (event == null) {
      return false;
    }
    long prev = settledNotifiedInstanceId.getAndSet(event.instanceId());
    if (prev == event.instanceId()) {
      return false;
    }
    if (settlementListener != null) {
      settlementListener.accept(event);
    }
    return true;
  }

  private long resolveFinishCharacterId(CombatArbitrationResult arbResult) {
    if (arbResult.finisherClaim().isPresent()) {
      return arbResult.finisherClaim().get().characterId();
    }
    return lifecycleEngine
        .activeInstance()
        .map(WorldBossService.BossInstance::finishCharacterId)
        .orElse(0L);
  }

  private void emitPhaseTransitions(List<PhaseTransitionEvent> events) {
    if (phaseListener == null) {
      return;
    }
    for (PhaseTransitionEvent event : events) {
      phaseListener.accept(event);
    }
  }

  private static AttackContext toAttackContext(long instanceId, DamageRequest req) {
    return new AttackContext(
        instanceId,
        req.characterId(),
        req.playerName(),
        req.guildId(),
        req.classType(),
        req.attacker(),
        req.bossActor(),
        req.attack(),
        req.externalMultiplier(),
        req.authoritativeMaxDps(),
        req.rawDamage(),
        req.attackTime(),
        req.hitTimestampNanos(),
        req.hitIdentity());
  }

  private static WorldBossService.DamageResult toDamageResult(CombatArbitrationResult arb) {
    return new WorldBossService.DamageResult(
        arb.applied(),
        arb.reason(),
        arb.appliedDamage(),
        arb.remainingHp(),
        arb.killedNow(),
        arb.status());
  }

  private static boolean isTerminal(LifecycleState state) {
    return state == LifecycleState.KILLED || state == LifecycleState.ESCAPED;
  }

  private static PipelineResult rejected(
      String reason, GuardResult guardResult, CombatArbitrationResult arbResult) {
    return new PipelineResult(false, reason, guardResult, arbResult, List.of(), false, null, null);
  }
}
