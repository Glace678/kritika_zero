/* 【模块职责】保存单个副本实例的华丽度实时状态，串联 L023StyleHitGate 门禁与 L023HardenedStyleEvaluator 加固演算。
 * 【上游入口与下游输出】仅由 L023AuthoritativeStyleTracker 在单实例锁内调用，输出只读 StyleSnapshot 与门禁视图。
 * 【线程模型与不变量】所有读写由调用方对当前实例加锁保护；单调时钟水位永不倒退，受击永久清除无伤标记并 fail-closed 扣分。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止回退到旧版 StyleDirectorEngine.evaluateStyle；变更后运行全部 L023*Test 验证。
 */

package org.jfzr.expansion.l023;

import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.CombatHitSignal;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.GatedHitResult;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.GuardSnapshotView;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleEventType;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleSnapshot;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.ActionCategory;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.ClockRiskSignal;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.StyleState;
import org.jfzr.expansion.l023.L023StyleHitGate.GateResult;
import org.jfzr.expansion.l023.L023StyleHitGate.HitAttempt;
import org.jfzr.feature.zenith.StyleDirectorEngine;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;

final class L023StyleRunState {
  private static final long NANOS_PER_MILLI = 1_000_000L;
  private static final long MAX_SAFE_MS = Long.MAX_VALUE / NANOS_PER_MILLI;
  private static final double SECONDARY_AIRBORNE_BONUS = 4.5;
  private static final double SECONDARY_TOUGHNESS_BONUS = 5.0;
  private static final double SECONDARY_COUNTER_BONUS = 3.0;
  private static final double SECONDARY_BACK_BONUS = 2.0;

  private final L023StyleHitGate hitGate = new L023StyleHitGate();
  private StyleState evalState;
  private double peakScore = StyleDirectorEngine.MIN_SCORE;
  private StyleRank peakRank = StyleRank.D;
  private int comboCount;
  private int peakCombo;
  private int validHits;
  private boolean noHitIntact = true;
  private long syntheticCastSeq;

  L023StyleRunState(L023HardenedStyleEvaluator evaluator) {
    this.evalState = evaluator.initialState();
  }

  GatedHitResult recordGatedHit(
      L023HardenedStyleEvaluator evaluator,
      HitAttempt attempt,
      ActionCategory category,
      double tacticalBonus,
      long serverNowMs) {
    GateResult gate = hitGate.evaluate(attempt, serverNowMs);
    if (!gate.accepted()) {
      GuardSnapshotView view = snapshotView(evaluator, msToNanos(serverNowMs));
      return new GatedHitResult(gate, view);
    }
    long eventNanos = msToNanos(attempt.eventTimeMs());
    int resolvedSkill = resolveSkillId(attempt.skillId());
    ActionCategory resolvedCategory = resolveCategory(category, attempt.basicAttack());
    applyEvaluatedHit(evaluator, resolvedSkill, resolvedCategory, tacticalBonus, eventNanos);
    return new GatedHitResult(gate, buildGuardView(evalState));
  }

  StyleSnapshot recordHit(L023HardenedStyleEvaluator evaluator, CombatHitSignal signal) {
    long eventMs = nanosToMs(signal.nowNanos());
    int skillCode = resolveSkillId(signal.skillCode());
    ActionCategory primary = resolvePrimaryCategory(signal);
    double tacticalBonus = resolveSecondaryTacticalBonus(signal, primary);
    HitAttempt synthetic =
        buildSyntheticAttempt(
            signal.characterId(),
            signal.authoritativeDamage(),
            skillCode,
            eventMs,
            primary == ActionCategory.BASIC);
    GateResult gate = hitGate.evaluate(synthetic, eventMs);
    if (!gate.accepted()) {
      return snapshot(evaluator, signal.nowNanos());
    }
    applyEvaluatedHit(evaluator, skillCode, primary, tacticalBonus, signal.nowNanos());
    return buildSnapshot(evalState);
  }

  StyleSnapshot recordSingleEvent(
      L023HardenedStyleEvaluator evaluator,
      long characterId,
      StyleEventType type,
      int skillCode,
      long nowNanos) {
    long eventMs = nanosToMs(nowNanos);
    int resolvedSkill =
        type == StyleEventType.BASIC_ATTACK
            ? L023AuthoritativeStyleTracker.BASIC_ATTACK_SKILL_CODE
            : resolveSkillId(skillCode);
    ActionCategory category = mapEventCategory(type);
    HitAttempt synthetic =
        buildSyntheticAttempt(
            characterId, 1.0, resolvedSkill, eventMs, category == ActionCategory.BASIC);
    GateResult gate = hitGate.evaluate(synthetic, eventMs);
    if (!gate.accepted()) {
      return snapshot(evaluator, nowNanos);
    }
    applyEvaluatedHit(evaluator, resolvedSkill, category, 0.0, nowNanos);
    return buildSnapshot(evalState);
  }

  StyleSnapshot recordDamaged(
      L023HardenedStyleEvaluator evaluator, double damageTaken, long nowNanos) {
    double penalty = resolveDamagePenalty(damageTaken);
    evalState = evaluator.applyDamagePenalty(evalState, penalty, nowNanos);
    comboCount = 0;
    noHitIntact = false;
    return buildSnapshot(evalState);
  }

  StyleSnapshot snapshot(L023HardenedStyleEvaluator evaluator, long nowNanos) {
    StyleState decayed = evaluator.applyDecay(evalState, nowNanos);
    return buildSnapshot(decayed);
  }

  GuardSnapshotView snapshotView(L023HardenedStyleEvaluator evaluator, long nowNanos) {
    StyleState decayed = evaluator.applyDecay(evalState, nowNanos);
    return buildGuardView(decayed);
  }

  private void applyEvaluatedHit(
      L023HardenedStyleEvaluator evaluator,
      int skillId,
      ActionCategory category,
      double tacticalBonus,
      long nowNanos) {
    long previousValidNanos = evalState.hasValidHit() ? evalState.lastValidHitNanos() : 0L;
    boolean hadValidHit = evalState.hasValidHit();
    StyleState next = evaluator.recordHit(evalState, skillId, category, tacticalBonus, nowNanos);
    evalState = next;
    if (next.clockRiskSignal() != ClockRiskSignal.NONE) {
      return;
    }
    updateComboOnValidHit(hadValidHit, previousValidNanos, nowNanos);
    if (next.score() > peakScore) {
      peakScore = next.score();
      peakRank = next.rank();
    }
  }

  private void updateComboOnValidHit(boolean hadValidHit, long previousNanos, long nowNanos) {
    if (comboCount > 0 && hadValidHit) {
      long elapsedNanos = nowNanos - previousNanos;
      if (elapsedNanos < 0L || elapsedNanos >= L023AuthoritativeStyleTracker.COMBO_WINDOW_NANOS) {
        comboCount = 0;
      }
    }
    comboCount++;
    validHits++;
    if (comboCount > peakCombo) {
      peakCombo = comboCount;
    }
  }

  private HitAttempt buildSyntheticAttempt(
      long characterId, double damage, int skillId, long eventMs, boolean basicAttack) {
    int attacker = positiveSerial(characterId);
    int target = attacker == Integer.MAX_VALUE ? 1 : attacker + 1;
    syntheticCastSeq++;
    return new HitAttempt(
        attacker, target, 1.0, false, false, damage, skillId, 0L, eventMs, syntheticCastSeq, 0, basicAttack);
  }

  private GuardSnapshotView buildGuardView(StyleState state) {
    return new GuardSnapshotView(
        buildSnapshot(state), hitGate.graceDeadlineMs(), state.recentHits().size());
  }

  private StyleSnapshot buildSnapshot(StyleState state) {
    int effectiveCombo = state.score() <= StyleDirectorEngine.MIN_SCORE ? 0 : comboCount;
    return new StyleSnapshot(
        true,
        state.score(),
        state.rank(),
        peakScore,
        peakRank,
        effectiveCombo,
        peakCombo,
        validHits,
        state.distinctSkills(),
        state.shannonEntropyBits(),
        noHitIntact,
        state.lastValidHitNanos());
  }

  private static ActionCategory resolveCategory(ActionCategory category, boolean basicAttack) {
    if (category != null) {
      return category;
    }
    return basicAttack ? ActionCategory.BASIC : ActionCategory.SKILL;
  }

  private static ActionCategory resolvePrimaryCategory(CombatHitSignal signal) {
    if (signal.exSkill()) {
      return ActionCategory.EX_SKILL;
    }
    if (signal.toughnessBroken()) {
      return ActionCategory.SUPER_ARMOR_BREAK;
    }
    if (signal.airborne()) {
      return ActionCategory.AIRBORNE_CHASE;
    }
    int code = resolveSkillId(signal.skillCode());
    return code > L023AuthoritativeStyleTracker.BASIC_ATTACK_SKILL_CODE
        ? ActionCategory.SKILL
        : ActionCategory.BASIC;
  }

  private static double resolveSecondaryTacticalBonus(
      CombatHitSignal signal, ActionCategory primary) {
    double bonus = 0.0;
    if (signal.airborne() && primary != ActionCategory.AIRBORNE_CHASE) {
      bonus += SECONDARY_AIRBORNE_BONUS;
    }
    if (signal.toughnessBroken() && primary != ActionCategory.SUPER_ARMOR_BREAK) {
      bonus += SECONDARY_TOUGHNESS_BONUS;
    }
    if (signal.counter()) {
      bonus += SECONDARY_COUNTER_BONUS;
    }
    if (signal.back()) {
      bonus += SECONDARY_BACK_BONUS;
    }
    return bonus;
  }

  private static ActionCategory mapEventCategory(StyleEventType type) {
    return switch (type) {
      case BASIC_ATTACK -> ActionCategory.BASIC;
      case SKILL_HIT -> ActionCategory.SKILL;
      case AIRBORNE_FOLLOWUP -> ActionCategory.AIRBORNE_CHASE;
      case TOUGHNESS_BREAK -> ActionCategory.SUPER_ARMOR_BREAK;
      case PERFECT_EVADE -> ActionCategory.PERFECT_EVADE;
      case PERFECT_PARRY -> ActionCategory.PERFECT_PARRY;
      case EX_SKILL -> ActionCategory.EX_SKILL;
      case PLAYER_DAMAGED -> ActionCategory.BASIC;
    };
  }

  private static double resolveDamagePenalty(double damageTaken) {
    if (!Double.isFinite(damageTaken) || damageTaken <= 0.0) {
      return damageTaken;
    }
    return Math.clamp(damageTaken, 15.0, 45.0);
  }

  private static int resolveSkillId(int skillCode) {
    return skillCode > 0 ? skillCode : L023AuthoritativeStyleTracker.BASIC_ATTACK_SKILL_CODE;
  }

  private static int positiveSerial(long characterId) {
    int folded = (int) (characterId & 0x7FFFFFFFL);
    return folded > 0 ? folded : 1;
  }

  private static long nanosToMs(long nanos) {
    if (nanos < 0L) {
      return -1L;
    }
    return nanos / NANOS_PER_MILLI;
  }

  static long msToNanos(long millis) {
    if (millis < 0L) {
      return -1L;
    }
    if (millis >= MAX_SAFE_MS) {
      return Long.MAX_VALUE;
    }
    return millis * NANOS_PER_MILLI;
  }
}
