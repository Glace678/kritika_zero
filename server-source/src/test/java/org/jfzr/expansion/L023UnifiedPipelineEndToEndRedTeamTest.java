/* 【模块职责】L023 统一权威评分管道与门面端到端红队验收测试，覆盖全部 4 类绕过与正常连招通关结算全链路。
 * 【上游入口与下游输出】独立 main() 入口，直接验证 L023StyleDirectorFacade、Tracker、Guard 与 SettlementBridge 协同。
 * 【线程模型与不变量】确定性单调时钟驱动，零外部依赖，断言唯一 [0,100] D→SSS 标尺、读取前衰减、防宏与全链路清零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L023 任一组件后必须全量通过本测试及另外 3 个 L023*Test。
 */

package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.RunMetrics;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleEventType;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleSnapshot;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.ActionCategory;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.RiskAuditRecord;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.SettlementResult;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.ViolationType;
import org.jfzr.expansion.l023.L023StyleDirectorFacade;
import org.jfzr.expansion.l023.L023StyleDirectorFacade.ReconciledSettlement;
import org.jfzr.expansion.l023.L023StyleHitGate;
import org.jfzr.expansion.l023.L023StyleHitGate.HitAttempt;
import org.jfzr.expansion.l023.L023StyleHitGate.RejectReason;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;

public final class L023UnifiedPipelineEndToEndRedTeamTest {
  private static final long MS = 1_000_000L;
  private static int checks;

  public static void main(String[] args) {
    testSingleSkillPlusEvadeParryMacroBlocked();
    testSixtyIdenticalBasicAttacksBlockedFromSss();
    testCorpseDummyZeroAndNanDamageNeverRefreshGrace();
    testClockRollbackFutureOverflowAndNanDamageFailClosed();
    testIdleSixtySecondsDecaysBeforeSnapshotAndReconcile();
    testDiverseComboReachesSssAndUnifiedCleanupClearsAllLayers();
    System.out.println("L023UnifiedPipelineEndToEndRedTeamTest PASS (" + checks + " checks)");
  }

  private static void testSingleSkillPlusEvadeParryMacroBlocked() {
    var facade = new L023StyleDirectorFacade();
    long charId = 9001L;
    String runId = "run-macro-evade";
    long t = 10_000L;

    double lastScore = 0.0;
    for (int i = 0; i < 30; i++) {
      boolean attack = (i % 2 == 0);
      int skillId = attack ? 2001 : 9001;
      ActionCategory category = attack ? ActionCategory.SKILL : ActionCategory.PERFECT_EVADE;
      var eval =
          facade.recordHit(
              charId, runId, validHit(301, skillId, 0L, t, 100L + i, 0, false), category, t);
      check(eval.gateResult().accepted(), "macro hit should pass gate");
      double current = eval.snapshot().currentScore();
      if (i >= 10) {
        check(
            Math.abs(current - lastScore) < 1e-9,
            "single-skill + evade macro gain must saturate to 0.0, delta=" + (current - lastScore));
      }
      lastScore = current;
      t += 150L;
    }
    StyleSnapshot snap = facade.snapshot(charId, runId, t);
    check(
        snap.peakRank().ordinal() < StyleRank.A.ordinal(),
        "single-skill + evade macro must never reach SS/SSS (or even A), got " + snap.peakRank());
    check(snap.peakScore() <= 100.0 && snap.currentScore() <= 100.0, "score must stay in [0,100]");

    // Same attack via L023AuthoritativeStyleTracker.recordEvent path must also be blocked.
    var tracker = new L023AuthoritativeStyleTracker();
    long tn = 20_000L * MS;
    StyleSnapshot trackerSnap = StyleSnapshot.empty();
    for (int i = 0; i < 30; i++) {
      StyleEventType type =
          (i % 2 == 0) ? StyleEventType.SKILL_HIT : StyleEventType.PERFECT_EVADE;
      int skillId = (i % 2 == 0) ? 2001 : 9001;
      trackerSnap = tracker.recordEvent(charId + 1, "run-macro-tracker", false, type, skillId, tn);
      tn += 150L * MS;
    }
    check(
        trackerSnap.peakRank().ordinal() < StyleRank.A.ordinal(),
        "tracker single-skill + evade macro must not reach SS/SSS, got " + trackerSnap.peakRank());
  }

  private static void testSixtyIdenticalBasicAttacksBlockedFromSss() {
    List<RiskAuditRecord> audits = new ArrayList<>();
    var facade = new L023StyleDirectorFacade(audits::add);
    long charId = 9002L;
    String runId = "run-60-basic";
    long t = 10_000L;

    double previousScore = 0.0;
    for (int i = 0; i < 60; i++) {
      var eval =
          facade.recordHit(
              charId, runId, validHit(302, 1, 0L, t, 200L + i, 0, true), ActionCategory.BASIC, t);
      check(eval.gateResult().accepted(), "basic hit #" + i + " should pass gate");
      double score = eval.snapshot().currentScore();
      check(score >= 0.0 && score <= 100.0, "score must stay in [0,100], got " + score);
      if (i >= 5) {
        check(
            Math.abs(score - previousScore) < 1e-9,
            "6th+ identical basic attack must grant 0.0 incremental score");
      }
      previousScore = score;
      t += 120L;
    }
    StyleSnapshot snap = facade.snapshot(charId, runId, t);
    check(
        snap.peakRank() == StyleRank.D && snap.currentRank() == StyleRank.D,
        "60x identical basic attack must remain capped at D, got " + snap.peakRank());

    // Client claiming 999 combo / SSS after 60x basic must be rejected & flagged.
    ReconciledSettlement settled =
        facade.reconcileAndArbitrate(
            charId,
            runId,
            999,
            StyleRank.SSS,
            t,
            new RunMetrics.Snapshot(10L, 1L, 0L, 80L, "B", "B"),
            t);
    check(settled.reconciliation().divergenceDetected(), "999/SSS claim must trigger divergence");
    check(
        settled.reconciliation().authoritative().peakRank() == StyleRank.D,
        "authoritative peakRank must remain D");
    check(
        settled.verdict().authoritativeRank() != StyleRank.SSS
            && settled.verdict().authoritativeRank() != StyleRank.SS,
        "60x basic settlement must not grant SS/SSS, got " + settled.verdict().authoritativeRank());
    check(!audits.isEmpty(), "divergence must emit risk audit record");
  }

  private static void testCorpseDummyZeroAndNanDamageNeverRefreshGrace() {
    List<RiskAuditRecord> audits = new ArrayList<>();
    var facade = new L023StyleDirectorFacade(audits::add);
    long charId = 9003L;
    String runId = "run-corpse-nan";

    var base =
        facade.recordHit(
            charId, runId, validHit(401, 101, 0L, 1_000L, 1L, 0, false), ActionCategory.SKILL, 1_000L);
    check(base.gateResult().accepted(), "initial valid hit should pass");
    long initialDeadline = base.gateResult().graceDeadlineMs();
    double initialScore = base.snapshot().currentScore();

    HitAttempt[] invalidHits = {
      new HitAttempt(100, 401, 0.0, false, false, 200.0, 102, 0L, 1_600L, 2L, 0, false),
      new HitAttempt(100, 401, 100.0, true, false, 200.0, 103, 0L, 1_700L, 3L, 0, false),
      new HitAttempt(100, 402, 500.0, false, true, 200.0, 104, 0L, 1_800L, 4L, 0, false),
      new HitAttempt(100, 403, 500.0, false, false, 0.0, 105, 0L, 1_900L, 5L, 0, false),
      new HitAttempt(100, 403, 500.0, false, false, Double.NaN, 106, 0L, 2_000L, 6L, 0, false)
    };
    for (HitAttempt bad : invalidHits) {
      var eval = facade.recordHit(charId, runId, bad, ActionCategory.EX_SKILL, bad.eventTimeMs());
      check(!eval.gateResult().accepted(), "invalid hit must be rejected");
      check(
          eval.gateResult().graceDeadlineMs() == initialDeadline,
          "rejected hit must not refresh 1500ms grace deadline");
      check(
          Math.abs(eval.snapshot().currentScore() - initialScore) < 1e-9,
          "rejected hit must not alter score");
    }
    check(
        audits.size() == 1 && audits.get(0).violationType() == ViolationType.CORPSE_OR_DUMMY_BOMBING,
        "5 invalid corpse/dummy/zero/NaN hits must emit 1 CORPSE_OR_DUMMY_BOMBING audit");
  }

  private static void testClockRollbackFutureOverflowAndNanDamageFailClosed() {
    List<RiskAuditRecord> audits = new ArrayList<>();
    var facade = new L023StyleDirectorFacade(audits::add);
    long charId = 9004L;
    String runId = "run-clock-nan";
    long t = 50_000L;

    ActionCategory[] combo = {
      ActionCategory.BASIC,
      ActionCategory.SKILL,
      ActionCategory.AIRBORNE_CHASE,
      ActionCategory.SUPER_ARMOR_BREAK,
      ActionCategory.PERFECT_EVADE,
      ActionCategory.EX_SKILL
    };
    for (int i = 0; i < combo.length; i++) {
      var eval =
          facade.recordHit(
              charId, runId, validHit(501, 500 + i, 0L, t, 10L + i, 0, i == 0), combo[i], t);
      check(eval.gateResult().accepted(), "diverse setup hit must pass");
      t += 150L;
    }
    StyleSnapshot peak = facade.snapshot(charId, runId, t);
    check(peak.currentRank() == StyleRank.SSS, "setup must reach SSS, got " + peak.currentRank());
    long anchorNanos = peak.lastValidHitNanos();

    // Backward timestamp hit must be rejected and never roll back lastValidHitNanos.
    var rollbackHit =
        facade.recordHit(
            charId,
            runId,
            validHit(501, 599, 0L, 1_000L, 99L, 0, false),
            ActionCategory.EX_SKILL,
            t + 100L);
    check(
        !rollbackHit.gateResult().accepted()
            && rollbackHit.gateResult().rejectReason() == RejectReason.CLOCK_ROLLBACK,
        "backward hit must be rejected as CLOCK_ROLLBACK");
    StyleSnapshot afterRollbackHit = facade.snapshot(charId, runId, t + 100L);
    check(
        afterRollbackHit.lastValidHitNanos() == anchorNanos,
        "lastValidHitNanos must never roll back");

    // Backward snapshot query must NOT freeze score; fail-closed decay must apply.
    StyleSnapshot backwardSnap =
        facade.tracker().snapshot(charId, runId, false, anchorNanos - 5_000L * MS);
    check(
        backwardSnap.currentScore() < peak.currentScore()
            && Double.isFinite(backwardSnap.currentScore()),
        "backward snapshot must fail-closed decay rather than freezing SSS");
    check(backwardSnap.lastValidHitNanos() == anchorNanos, "watermark must remain monotonic");

    // Future jump hit must be rejected as CLOCK_FUTURE.
    var futureHit =
        facade.recordHit(
            charId,
            runId,
            validHit(501, 600, 0L, t + 90_000L, 100L, 0, false),
            ActionCategory.EX_SKILL,
            t + 200L);
    check(
        !futureHit.gateResult().accepted()
            && futureHit.gateResult().rejectReason() == RejectReason.CLOCK_FUTURE,
        "future hit must be rejected as CLOCK_FUTURE");

    // NaN damage penalty must fail-closed (drop >= 2 tiers from SSS, clear noHitIntact, finite).
    StyleSnapshot afterNanDmg = facade.recordDamaged(charId, runId, Double.NaN, t + 300L);
    check(
        Double.isFinite(afterNanDmg.currentScore())
            && afterNanDmg.currentRank().ordinal() <= StyleRank.S.ordinal(),
        "NaN damage must fail-closed drop >= 2 tiers, got " + afterNanDmg.currentRank());
    check(!afterNanDmg.noHitIntact(), "NaN damage must clear noHitIntact");
    check(
        audits.stream().anyMatch(a -> a.violationType() == ViolationType.CLOCK_ANOMALY),
        "clock attacks must emit CLOCK_ANOMALY audit");
  }

  private static void testIdleSixtySecondsDecaysBeforeSnapshotAndReconcile() {
    List<RiskAuditRecord> audits = new ArrayList<>();
    var facade = new L023StyleDirectorFacade(audits::add);
    long charId = 9005L;
    String runId = "run-idle-60s";
    long t0 = 10_000L;

    facade.recordHit(
        charId, runId, validHit(601, 601, 0L, t0, 1L, 0, true), ActionCategory.BASIC, t0);
    facade.recordHit(
        charId,
        runId,
        validHit(601, 602, 0L, t0 + 200L, 2L, 0, false),
        ActionCategory.SKILL,
        t0 + 200L);
    StyleSnapshot active = facade.snapshot(charId, runId, t0 + 200L);
    check(active.currentScore() > 0.0, "active score should be positive");

    // Idle for 60 seconds -> both snapshot and reconcileClientReport must decay to 0.0 / D.
    long tIdle = t0 + 60_200L;
    StyleSnapshot idleSnap = facade.snapshot(charId, runId, tIdle);
    check(
        idleSnap.currentScore() == 0.0
            && idleSnap.currentRank() == StyleRank.D
            && idleSnap.comboCount() == 0,
        "60s idle snapshot must decay to 0.0 / D / 0 combo, got " + idleSnap);

    SettlementResult reconciled =
        facade.reconcileClientReport(charId, runId, 999, StyleRank.SSS, tIdle, tIdle);
    check(
        reconciled.authoritative().currentScore() == 0.0
            && reconciled.authoritative().currentRank() == StyleRank.D,
        "reconcileClientReport must apply decay before reading, got " + reconciled.authoritative());
    check(
        reconciled.divergenceDetected(),
        "client claiming 999/SSS after 60s idle must trigger divergence risk audit");
    check(
        audits.stream()
            .anyMatch(a -> a.violationType() == ViolationType.FAKE_COMBO_OR_RANK_DIVERGENCE),
        "must emit FAKE_COMBO_OR_RANK_DIVERGENCE audit");
  }

  private static void testDiverseComboReachesSssAndUnifiedCleanupClearsAllLayers() {
    var facade = new L023StyleDirectorFacade();
    long charId = 9006L;
    String runA = "run-clean-A";
    String runB = "run-clean-B";
    long t = 30_000L;

    ActionCategory[] seq = {
      ActionCategory.BASIC,
      ActionCategory.SKILL,
      ActionCategory.AIRBORNE_CHASE,
      ActionCategory.SUPER_ARMOR_BREAK,
      ActionCategory.PERFECT_EVADE,
      ActionCategory.EX_SKILL
    };
    for (int i = 0; i < seq.length; i++) {
      var eval =
          facade.recordHit(
              charId, runA, validHit(701, 700 + i, 0L, t, 50L + i, 0, i == 0), seq[i], t);
      check(eval.gateResult().accepted(), "diverse combo hit should pass");
      t += 150L;
    }

    RunMetrics.Snapshot metrics = new RunMetrics.Snapshot(15L, 0L, 0L, 150L, "SS", "SS");
    ReconciledSettlement settled =
        facade.reconcileAndArbitrate(charId, runA, 6, StyleRank.SSS, t, metrics, t);
    check(!settled.reconciliation().divergenceDetected(), "honest SSS player must not be flagged");
    check(settled.verdict().authoritativeRank() == StyleRank.SSS, "verdict must be SSS");
    check("SS".equals(settled.verdict().wireGrade()), "wireGrade must map SSS -> SS");

    // Stage leave / fail / cross-map clears tracker, guard, and frozen settlement verdicts together.
    facade.resetRun(charId, runA);
    StyleSnapshot afterReset = facade.snapshot(charId, runA, t + 100L);
    check(!afterReset.validRun() && afterReset.peakRank() == StyleRank.D, "runA must be cleared");
    var postResetVerdict =
        facade.arbitrateSettlement(charId, runA, false, null, (t + 100L) * MS);
    check(
        !postResetVerdict.duplicateSettlement() && !postResetVerdict.validRun(),
        "frozen settlement verdict must also be cleared on resetRun");

    StyleSnapshot runBSnap = facade.snapshot(charId, runB, t + 200L);
    check(!runBSnap.validRun() && runBSnap.peakRank() == StyleRank.D, "runB must not inherit SSS");
  }

  private static HitAttempt validHit(
      int target,
      int skillId,
      long cooldownMs,
      long timeMs,
      long castId,
      int segment,
      boolean basic) {
    return new HitAttempt(
        100, target, 1000.0, false, false, 250.0, skillId, cooldownMs, timeMs, castId, segment, basic);
  }

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("L023 E2E 断言失败: " + message);
    }
  }
}
