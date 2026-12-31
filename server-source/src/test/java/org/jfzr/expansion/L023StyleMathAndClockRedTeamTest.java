/* 【模块职责】L023 加固版风格评分内核红队边界与单调时钟回归测试。
 * 【上游入口与下游输出】独立 main() 确定性验证入口，零外部依赖，断言全部数学、防宏、时钟与受击不变量。
 * 【线程模型与不变量】单线程确定性纳秒时间轴驱动，不触碰数据库与线上状态，失败立即抛出 AssertionError。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖 L023HardenedStyleEvaluator 契约；改动内核后必须全量通过本测试。
 */

package org.jfzr.expansion;

import java.util.List;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.ActionCategory;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.ClockRiskSignal;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.HitSample;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.StyleState;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;

public final class L023StyleMathAndClockRedTeamTest {
  private static final long MS = 1_000_000L;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  public static void main(String[] args) {
    testSingleSkillRepeatDecaysToZeroAndBlocksMacro();
    testAlternatingComboClimbsToSssAndWindowBounds();
    testFirstHitInitAndPostFullDecayReset();
    testMonotonicClockRedTeamRejectsBackwardOverflowAndExtremeIdle();
    testFailClosedDamagePenaltyAndNonFiniteSanitization();
    System.out.println("PASS L023StyleMathAndClockRedTeamTest: spamDecay=OK comboSss=OK"
        + " initReset=OK monotonicClock=OK failClosedDamage=OK");
  }

  private static void testSingleSkillRepeatDecaysToZeroAndBlocksMacro() {
    var evaluator = new L023HardenedStyleEvaluator();
    StyleState state = evaluator.initialState();
    long now = 10_000L * MS;
    double previousDelta = Double.POSITIVE_INFINITY;

    for (int i = 1; i <= 20; i++) {
      now += 200L * MS;
      state = evaluator.recordHit(state, 1001, ActionCategory.SKILL, now);
      check(Double.isFinite(state.score()) && Double.isFinite(state.lastDeltaScore()),
          "Repeat hit #" + i + " score and delta must be finite");
      if (i <= L023HardenedStyleEvaluator.MAX_REPEAT_STREAK_FOR_GAIN) {
        check(state.lastDeltaScore() > 0.0 && state.lastDeltaScore() < previousDelta,
            "Repeat hit #" + i + " must decay exponentially");
        previousDelta = state.lastDeltaScore();
      } else {
        check(state.lastDeltaScore() == 0.0,
            "Repeat hit #" + i + " must have strictly 0.0 incremental gain");
      }
    }
    check(state.rank() == StyleRank.D,
        "20x single SKILL repeat must stay in D rank, got " + state.rank());
    check(state.shannonEntropyBits() == 0.0 && state.noDamageBonus() == 0.0,
        "Single-skill spam has 0 entropy and 0 no-damage bonus");

    // Macro attempt: 1 offensive skill interleaved with parry/evade cannot reach high ranks
    StyleState macro = evaluator.initialState();
    long macroNow = 50_000L * MS;
    for (int i = 0; i < 20; i++) {
      macroNow += 150L * MS;
      ActionCategory cat = (i % 2 == 0) ? ActionCategory.SKILL : ActionCategory.PERFECT_PARRY;
      int skillId = (i % 2 == 0) ? 2001 : 9001;
      macro = evaluator.recordHit(macro, skillId, cat, macroNow);
    }
    check(macro.rank().ordinal() < StyleRank.A.ordinal(),
        "Single-skill + parry macro must never farm high rank, got " + macro.rank());
    check(macro.lastDeltaScore() == 0.0,
        "Sustained single-offensive-skill macro must saturate to 0.0 incremental gain");
  }

  private static void testAlternatingComboClimbsToSssAndWindowBounds() {
    var evaluator = new L023HardenedStyleEvaluator();
    StyleState state = evaluator.initialState();
    long now = 1_000L * MS;

    ActionCategory[] categories = {
        ActionCategory.BASIC,
        ActionCategory.SKILL,
        ActionCategory.AIRBORNE_CHASE,
        ActionCategory.SUPER_ARMOR_BREAK,
        ActionCategory.PERFECT_EVADE,
        ActionCategory.EX_SKILL,
        ActionCategory.PERFECT_PARRY,
        ActionCategory.BASIC,
        ActionCategory.SKILL,
        ActionCategory.AIRBORNE_CHASE,
        ActionCategory.SUPER_ARMOR_BREAK,
        ActionCategory.EX_SKILL
    };
    for (int i = 0; i < categories.length; i++) {
      now += 250L * MS;
      state = evaluator.recordHit(state, 3000 + i, categories[i], now);
      check(state.recentHits().size() <= L023HardenedStyleEvaluator.WINDOW_CAPACITY,
          "Sliding window must stay bounded at WINDOW_CAPACITY");
    }

    check(state.rank() == StyleRank.SSS && state.score() >= 92.0 && state.score() <= 100.0,
        "Diverse alternating combo must smoothly reach SSS, got " + state.rank() + "/" + state.score());
    check(state.shannonEntropyBits() > 2.5,
        "Diverse sliding window must produce high Shannon entropy");
    check(state.noDamageBonus() > 0.0,
        "Clean diverse combo must accumulate positive no-damage bonus");
    check(state.distinctSkills() == L023HardenedStyleEvaluator.WINDOW_CAPACITY,
        "Distinct skills in full diverse window must equal WINDOW_CAPACITY");
  }

  private static void testFirstHitInitAndPostFullDecayReset() {
    var evaluator = new L023HardenedStyleEvaluator();
    StyleState init = evaluator.initialState();
    check(init.lastValidHitNanos() == 0L && !init.hasValidHit(),
        "Initial state starts with lastValidHitNanos == 0 and uninitialized");

    // Negative System.nanoTime() first hit must initialize cleanly without clock anomaly
    long firstHitNanos = -5_000L * MS;
    StyleState afterFirst = evaluator.recordHit(init, 101, ActionCategory.BASIC, firstHitNanos);
    check(afterFirst.hasValidHit() && afterFirst.lastValidHitNanos() == firstHitNanos,
        "First hit initializes lastValidHitNanos even when negative");
    check(afterFirst.clockRiskSignal() == ClockRiskSignal.NONE && afterFirst.clockAnomalyCount() == 0,
        "First hit must not trigger clock anomaly");

    // Build score then decay for 2 hours -> cleanly resets to 0.0 / D and clears window
    StyleState built = evaluator.recordHit(
        afterFirst, 102, ActionCategory.EX_SKILL, firstHitNanos + 300L * MS);
    long twoHoursLater = built.lastValidHitNanos() + 7_200_000L * MS;
    StyleState decayed = evaluator.applyDecay(built, twoHoursLater);
    check(decayed.score() == 0.0 && decayed.rank() == StyleRank.D
        && decayed.recentHits().isEmpty() && decayed.noDamageBonus() == 0.0,
        "Extreme idle cleanly clamps to 0.0/D and resets sliding window");

    // Fresh combo after window clear
    StyleState resumed = evaluator.recordHit(
        decayed, 201, ActionCategory.AIRBORNE_CHASE, twoHoursLater + 100L * MS);
    check(Double.isFinite(resumed.score()) && resumed.score() > 0.0
        && resumed.distinctSkills() == 1 && resumed.repeatStreak() == 1,
        "First round after window clear computes cleanly without stale streak or NaN");
  }

  private static void testMonotonicClockRedTeamRejectsBackwardOverflowAndExtremeIdle() {
    var evaluator = new L023HardenedStyleEvaluator();
    long t0 = 100_000L * MS;
    StyleState s = evaluator.recordHit(evaluator.initialState(), 1, ActionCategory.BASIC, t0);
    s = evaluator.recordHit(s, 2, ActionCategory.SKILL, t0 + 200L * MS);
    s = evaluator.recordHit(s, 3, ActionCategory.AIRBORNE_CHASE, t0 + 400L * MS);
    s = evaluator.recordHit(s, 4, ActionCategory.EX_SKILL, t0 + 600L * MS);
    long anchorNanos = s.lastValidHitNanos();
    double anchorScore = s.score();

    // Within 1500ms grace period: no decay
    StyleState withinGrace = evaluator.applyDecay(s, anchorNanos + 1500L * MS);
    check(withinGrace.score() == anchorScore && withinGrace.clockRiskSignal() == ClockRiskSignal.NONE,
        "Exact 1500ms forward stays within grace period");

    // Backward timestamp on recordHit: rejected, does not refresh anchor, records risk signal
    StyleState backHit = evaluator.recordHit(s, 5, ActionCategory.EX_SKILL, anchorNanos - 999_999L * MS);
    check(backHit.clockRiskSignal() == ClockRiskSignal.CLOCK_BACKWARD
        && backHit.clockAnomalyCount() == 1
        && backHit.lastValidHitNanos() == anchorNanos
        && backHit.score() == anchorScore,
        "Backward recordHit must not refresh grace anchor or grant score");

    // Backward timestamp on applyDecay (and Long.MIN_VALUE): must not freeze grace period
    StyleState backDecay = evaluator.applyDecay(s, Long.MIN_VALUE);
    check(backDecay.clockRiskSignal() == ClockRiskSignal.CLOCK_BACKWARD
        && backDecay.lastValidHitNanos() == anchorNanos
        && backDecay.score() < anchorScore
        && Double.isFinite(backDecay.score()),
        "Long.MIN_VALUE backward decay triggers risk signal and fails closed instead of freezing");

    // Overflow: lastValidHitNanos = Long.MIN_VALUE, nowNanos = Long.MAX_VALUE
    StyleState minAnchor = evaluator.recordHit(
        evaluator.initialState(), 10, ActionCategory.EX_SKILL, Long.MIN_VALUE);
    StyleState overflowDecay = evaluator.applyDecay(minAnchor, Long.MAX_VALUE);
    check(overflowDecay.clockRiskSignal() == ClockRiskSignal.CLOCK_OVERFLOW
        && overflowDecay.lastValidHitNanos() == Long.MIN_VALUE
        && Double.isFinite(overflowDecay.score()),
        "Long.MAX_VALUE - Long.MIN_VALUE overflow triggers CLOCK_OVERFLOW without NaN");

    // Huge valid forward jump without overflow: clamps to 0.0 / D cleanly
    StyleState hugeForward = evaluator.applyDecay(s, Long.MAX_VALUE);
    check(hugeForward.score() == 0.0 && hugeForward.rank() == StyleRank.D
        && Double.isFinite(hugeForward.shannonEntropyBits()),
        "Huge forward monotonic jump clamps safely to 0.0 / D without underflow or NaN");
  }

  private static void testFailClosedDamagePenaltyAndNonFiniteSanitization() {
    var evaluator = new L023HardenedStyleEvaluator();
    StyleState sss = buildSssState(evaluator, 10_000L * MS);
    check(sss.rank() == StyleRank.SSS && sss.noDamageBonus() > 0.0,
        "Precondition: state at SSS with positive no-damage bonus");

    double[] badPenalties = {
        Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -25.0, 0.0
    };
    for (double bad : badPenalties) {
      StyleState hit = evaluator.applyDamagePenalty(sss, bad);
      check(hit.damageInputSanitized(),
          "Invalid penalty " + bad + " must mark damageInputSanitized");
      check(hit.noDamageBonus() == 0.0,
          "Invalid penalty " + bad + " must reset noDamageBonus to 0.0");
      check(hit.rank().ordinal() <= StyleRank.S.ordinal(),
          "Fail-closed damage from SSS must drop at least 2 tiers, got " + hit.rank());
      check(Double.isFinite(hit.score()) && Double.isFinite(hit.shannonEntropyBits()),
          "Fail-closed damage output must stay strictly finite");
    }

    // Valid damage penalty also drops rank and resets no-damage bonus
    StyleState normalHit = evaluator.applyDamagePenalty(sss, 20.0);
    check(!normalHit.damageInputSanitized() && normalHit.noDamageBonus() == 0.0
        && normalHit.rank().ordinal() < StyleRank.SSS.ordinal(),
        "Normal damage penalty drops rank and resets no-damage bonus");

    // Corrupted StyleState with NaN fields is sanitized on construction and in StyleReport
    StyleState corrupted = new StyleState(
        Double.NaN, Double.POSITIVE_INFINITY, Double.NaN, StyleRank.SSS, 3, 1,
        Double.NaN, 1000L, true, null, -5, false, List.of(new HitSample(1, ActionCategory.BASIC)));
    var report = corrupted.toStyleReport();
    check(Double.isFinite(report.score()) && report.score() == 0.0
        && Double.isFinite(report.shannonEntropyBits()) && report.shannonEntropyBits() == 0.0
        && report.rank() == StyleRank.D,
        "Corrupted NaN/Inf state must sanitize to finite 0.0/D in both state and StyleReport");
  }

  private static StyleState buildSssState(L023HardenedStyleEvaluator evaluator, long startNanos) {
    StyleState state = evaluator.initialState();
    ActionCategory[] seq = {
        ActionCategory.BASIC,
        ActionCategory.SKILL,
        ActionCategory.AIRBORNE_CHASE,
        ActionCategory.SUPER_ARMOR_BREAK,
        ActionCategory.PERFECT_EVADE,
        ActionCategory.EX_SKILL,
        ActionCategory.PERFECT_PARRY
    };
    long now = startNanos;
    for (int i = 0; i < seq.length; i++) {
      now += 200L * MS;
      state = evaluator.recordHit(state, 500 + i, seq[i], now);
    }
    return state;
  }
}
