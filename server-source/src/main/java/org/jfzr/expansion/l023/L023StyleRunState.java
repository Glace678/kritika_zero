/* 【模块职责】保存单个副本实例的华丽度实时状态、连招滑窗、衰减补偿与受击惩罚演进逻辑。
 * 【上游入口与下游输出】仅由 L023AuthoritativeStyleTracker 在单实例锁内调用，输出只读 StyleSnapshot。
 * 【线程模型与不变量】所有读写由调用方对当前实例加锁保护；单调时钟不可倒退，受击永久清除无伤标记。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更计分或衰减逻辑后运行 L023StyleDirectorLifecycleTest 验证。
 */

package org.jfzr.expansion.l023;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.CombatHitSignal;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleEventType;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleSnapshot;
import org.jfzr.feature.zenith.StyleDirectorEngine;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleReport;

final class L023StyleRunState {
  private final Deque<Integer> recentSkills =
      new ArrayDeque<>(L023AuthoritativeStyleTracker.RECENT_SKILL_WINDOW);
  private double currentScore = StyleDirectorEngine.MIN_SCORE;
  private StyleRank currentRank = StyleRank.D;
  private double peakScore = StyleDirectorEngine.MIN_SCORE;
  private StyleRank peakRank = StyleRank.D;
  private double shannonEntropyBits;
  private int distinctSkills;
  private int comboCount;
  private int peakCombo;
  private int validHits;
  private int perfectParries;
  private int perfectEvades;
  private int superArmorBreaks;
  private int airborneCount;
  private int exSkillCount;
  private double penaltyOffset;
  private boolean noHitIntact = true;
  private long lastValidHitNanos;

  StyleSnapshot recordHit(StyleDirectorEngine engine, CombatHitSignal signal) {
    applyDecayBeforeMutation(engine, signal.nowNanos());
    updateComboOnValidHit(signal.nowNanos());
    int code =
        signal.skillCode() > 0
            ? signal.skillCode()
            : L023AuthoritativeStyleTracker.BASIC_ATTACK_SKILL_CODE;
    pushSkillCode(code);
    if (signal.toughnessBroken()) {
      superArmorBreaks++;
    }
    if (signal.airborne()) {
      airborneCount++;
    }
    if (signal.exSkill()) {
      exSkillCount++;
    }
    recomputeScore(engine, signal.counter(), signal.back());
    lastValidHitNanos = signal.nowNanos();
    return buildSnapshot(currentScore, currentRank);
  }

  StyleSnapshot recordSingleEvent(
      StyleDirectorEngine engine, StyleEventType type, int skillCode, long nowNanos) {
    applyDecayBeforeMutation(engine, nowNanos);
    updateComboOnValidHit(nowNanos);
    int code =
        skillCode > 0 ? skillCode : L023AuthoritativeStyleTracker.BASIC_ATTACK_SKILL_CODE;
    switch (type) {
      case BASIC_ATTACK -> pushSkillCode(L023AuthoritativeStyleTracker.BASIC_ATTACK_SKILL_CODE);
      case SKILL_HIT -> pushSkillCode(code);
      case AIRBORNE_FOLLOWUP -> {
        pushSkillCode(code);
        airborneCount++;
      }
      case TOUGHNESS_BREAK -> {
        pushSkillCode(code);
        superArmorBreaks++;
      }
      case PERFECT_EVADE -> {
        pushSkillCode(code);
        perfectEvades++;
      }
      case PERFECT_PARRY -> {
        pushSkillCode(code);
        perfectParries++;
      }
      case EX_SKILL -> {
        pushSkillCode(code);
        exSkillCount++;
      }
      case PLAYER_DAMAGED -> {
        // Handled via recordDamaged.
      }
    }
    recomputeScore(engine, false, false);
    lastValidHitNanos = nowNanos;
    return buildSnapshot(currentScore, currentRank);
  }

  StyleSnapshot recordDamaged(StyleDirectorEngine engine, double damageTaken, long nowNanos) {
    applyDecayBeforeMutation(engine, nowNanos);
    double penalty = resolveDamagePenalty(damageTaken);
    StyleReport penalized = engine.applyDamagePenalty(currentReport(), penalty);
    double actualDrop = Math.max(0.0, currentScore - penalized.score());
    penaltyOffset = Math.min(StyleDirectorEngine.MAX_SCORE, penaltyOffset + actualDrop);
    currentScore = penalized.score();
    currentRank = penalized.rank();
    comboCount = 0;
    noHitIntact = false;
    return buildSnapshot(currentScore, currentRank);
  }

  StyleSnapshot snapshot(StyleDirectorEngine engine, long nowNanos) {
    StyleReport decayed = projectDecayedReport(engine, nowNanos);
    return buildSnapshot(decayed.score(), decayed.rank());
  }

  private void applyDecayBeforeMutation(StyleDirectorEngine engine, long nowNanos) {
    if (lastValidHitNanos <= 0L) {
      return;
    }
    StyleReport decayed = projectDecayedReport(engine, nowNanos);
    double drop = Math.max(0.0, currentScore - decayed.score());
    if (drop <= 0.0) {
      return;
    }
    currentScore = decayed.score();
    currentRank = decayed.rank();
    if (currentScore <= StyleDirectorEngine.MIN_SCORE) {
      resetDecayedChain();
      return;
    }
    penaltyOffset = Math.min(StyleDirectorEngine.MAX_SCORE, penaltyOffset + drop);
  }

  private void resetDecayedChain() {
    recentSkills.clear();
    perfectParries = 0;
    perfectEvades = 0;
    superArmorBreaks = 0;
    airborneCount = 0;
    exSkillCount = 0;
    comboCount = 0;
    penaltyOffset = 0.0;
    shannonEntropyBits = 0.0;
    distinctSkills = 0;
  }

  private void updateComboOnValidHit(long nowNanos) {
    if (comboCount > 0
        && lastValidHitNanos > 0L
        && nowNanos - lastValidHitNanos >= L023AuthoritativeStyleTracker.COMBO_WINDOW_NANOS) {
      comboCount = 0;
    }
    comboCount++;
    validHits++;
    if (comboCount > peakCombo) {
      peakCombo = comboCount;
    }
  }

  private void pushSkillCode(int skillCode) {
    if (recentSkills.size() >= L023AuthoritativeStyleTracker.RECENT_SKILL_WINDOW) {
      recentSkills.removeFirst();
    }
    recentSkills.addLast(skillCode);
  }

  private void recomputeScore(StyleDirectorEngine engine, boolean counter, boolean back) {
    StyleReport evaluated =
        engine.evaluateStyle(
            new ArrayList<>(recentSkills), perfectParries, perfectEvades, superArmorBreaks);
    boolean spammed = evaluated.distinctSkills() <= 1 && recentSkills.size() >= 3;
    if (!spammed && penaltyOffset > 0.0) {
      penaltyOffset =
          Math.max(0.0, penaltyOffset - L023AuthoritativeStyleTracker.PENALTY_RECOVERY_PER_HIT);
    }
    double extraBonus =
        Math.min(24.0, airborneCount * L023AuthoritativeStyleTracker.AIRBORNE_BONUS)
            + Math.min(24.0, exSkillCount * L023AuthoritativeStyleTracker.EX_SKILL_BONUS);
    if (counter) {
      extraBonus += L023AuthoritativeStyleTracker.COUNTER_BONUS;
    }
    if (back) {
      extraBonus += L023AuthoritativeStyleTracker.BACK_ATTACK_BONUS;
    }
    double multiplier = spammed ? 0.35 : 1.0;
    double rawTarget =
        Math.clamp(
            evaluated.score() + extraBonus * multiplier,
            StyleDirectorEngine.MIN_SCORE,
            StyleDirectorEngine.MAX_SCORE);
    double nextScore =
        Math.clamp(
            rawTarget - penaltyOffset,
            StyleDirectorEngine.MIN_SCORE,
            StyleDirectorEngine.MAX_SCORE);
    currentScore = nextScore;
    currentRank = L023AuthoritativeStyleTracker.rankForScore(nextScore);
    shannonEntropyBits = evaluated.shannonEntropyBits();
    distinctSkills = evaluated.distinctSkills();
    if (nextScore > peakScore) {
      peakScore = nextScore;
      peakRank = currentRank;
    }
  }

  private StyleReport projectDecayedReport(StyleDirectorEngine engine, long nowNanos) {
    StyleReport base = currentReport();
    if (lastValidHitNanos <= 0L || nowNanos <= lastValidHitNanos) {
      return base;
    }
    long elapsedIdleMs = (nowNanos - lastValidHitNanos) / 1_000_000L;
    return engine.applyDecay(base, elapsedIdleMs);
  }

  private StyleReport currentReport() {
    return new StyleReport(shannonEntropyBits, currentScore, currentRank, distinctSkills);
  }

  private static double resolveDamagePenalty(double damageTaken) {
    if (!Double.isFinite(damageTaken) || damageTaken <= 0.0) {
      return L023AuthoritativeStyleTracker.DEFAULT_DAMAGE_PENALTY;
    }
    return Math.clamp(damageTaken, 15.0, 45.0);
  }

  private StyleSnapshot buildSnapshot(double score, StyleRank rank) {
    return new StyleSnapshot(
        true,
        score,
        rank,
        peakScore,
        peakRank,
        comboCount,
        peakCombo,
        validHits,
        distinctSkills,
        shannonEntropyBits,
        noHitIntact,
        lastValidHitNanos);
  }
}
