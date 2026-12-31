/* 【模块职责】L023 服务端权威华丽度实时导演与通关结算桥接确定性回归测试。
 * 【上游入口与下游输出】独立 main() 入口，验证 D→SSS 晋升、1500ms 宽限与 12 分/秒衰减、受击跌落、跨图清零与权威仲裁。
 * 【线程模型与不变量】纯内存确定性单调时钟驱动，不读写线上数据库或原版资源，退出码 0 代表全量断言通过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整华丽度系数或结算规则后必须同步更新并重跑本回归用例。
 */

package org.jfzr.expansion;

import java.util.EnumSet;
import java.util.Set;
import org.jfzr.balance.RunMetrics;
import org.jfzr.combat.SkillCast;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.CombatHitSignal;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleEventType;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleSnapshot;
import org.jfzr.expansion.l023.L023StyleSettlementBridge;
import org.jfzr.expansion.l023.L023StyleSettlementBridge.SettlementVerdict;
import org.jfzr.feature.zenith.StyleDirectorEngine;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;

public final class L023StyleDirectorLifecycleTest {
  private static final long MS = 1_000_000L;

  public static void main(String[] args) {
    verifyProgressionFromDToSssAndSpamSuppression();
    verifyDecayGracePeriodAndRate();
    verifyDamageDropNoHitResetAndRecovery();
    verifyExitCrossMapAndRunSwitchCleanup();
    verifySettlementArbitrationWireCompatAndIdempotency();
    verifyEdgeCasesAndRollbackSwitch();
    System.out.println("L023_STYLE_DIRECTOR_LIFECYCLE_TEST_PASSED");
  }

  private static void verifyProgressionFromDToSssAndSpamSuppression() {
    var tracker = new L023AuthoritativeStyleTracker();
    long charId = 1001L;
    String runId = "run-progression-01";
    long t = 10_000L * MS;

    Set<StyleRank> observed = EnumSet.noneOf(StyleRank.class);
    StyleSnapshot s1 = tracker.recordEvent(charId, runId, false, StyleEventType.BASIC_ATTACK, 1, t);
    observed.add(s1.currentRank());
    check(s1.currentRank() == StyleRank.D, "first basic hit should start at D, got " + s1.currentRank());
    check(s1.noHitIntact(), "noHitIntact should start true");

    StyleSnapshot s2 = tracker.recordAuthoritativeHit(
        new CombatHitSignal(charId, runId, false, 102, 500.0, false, false, false, false, false, t + 200 * MS));
    observed.add(s2.currentRank());
    check(s2.currentRank() == StyleRank.C, "second distinct skill should reach C, got " + s2.currentRank());

    StyleSnapshot s3 = tracker.recordAuthoritativeHit(
        new CombatHitSignal(charId, runId, false, 103, 620.0, false, false, false, false, false, t + 400 * MS));
    observed.add(s3.currentRank());
    check(s3.currentRank() == StyleRank.B, "third distinct skill should reach B, got " + s3.currentRank());

    StyleSnapshot s4 = tracker.recordAuthoritativeHit(
        new CombatHitSignal(charId, runId, false, 104, 700.0, false, false, false, false, false, t + 600 * MS));
    observed.add(s4.currentRank());
    check(s4.currentRank() == StyleRank.A, "fourth distinct skill should reach A, got " + s4.currentRank());

    StyleSnapshot s5 = tracker.recordAuthoritativeHit(
        new CombatHitSignal(charId, runId, false, 105, 850.0, true, false, false, false, false, t + 800 * MS));
    observed.add(s5.currentRank());
    check(s5.currentRank() == StyleRank.SS || s5.currentRank() == StyleRank.S,
        "airborne fifth skill should reach S/SS, got " + s5.currentRank());

    StyleSnapshot s6 = tracker.recordAuthoritativeHit(
        new CombatHitSignal(charId, runId, false, 106, 1200.0, true, true, true, false, true, t + 1000 * MS));
    observed.add(s6.currentRank());
    check(s6.currentRank() == StyleRank.SSS, "toughness break + airborne + EX should reach SSS, got " + s6.currentRank());
    check(s6.peakRank() == StyleRank.SSS, "peakRank should be SSS");
    check(s6.peakCombo() == 6, "peakCombo should be 6, got " + s6.peakCombo());
    check(observed.contains(StyleRank.D) && observed.contains(StyleRank.SSS), "must traverse D to SSS");

    // Verify single-skill spam suppression stays suppressed in D.
    String spamRun = "run-spam-02";
    StyleSnapshot spam = StyleSnapshot.empty();
    for (int i = 0; i < 6; i++) {
      spam = tracker.recordEvent(charId + 1, spamRun, false, StyleEventType.BASIC_ATTACK, 1, t + i * 200 * MS);
    }
    check(spam.currentRank() == StyleRank.D, "single skill spam must remain suppressed in D, got " + spam.currentRank());
    check(spam.distinctSkills() == 1, "spam distinctSkills must be 1");
  }

  private static void verifyDecayGracePeriodAndRate() {
    var tracker = new L023AuthoritativeStyleTracker();
    long charId = 2002L;
    String runId = "run-decay-01";
    long t0 = 50_000L * MS;

    tracker.recordAuthoritativeHit(
        new CombatHitSignal(charId, runId, false, 201, 400.0, false, false, false, false, false, t0));
    tracker.recordAuthoritativeHit(
        new CombatHitSignal(charId, runId, false, 202, 400.0, false, false, false, false, false, t0 + 200 * MS));
    tracker.recordAuthoritativeHit(
        new CombatHitSignal(charId, runId, false, 203, 400.0, false, true, false, false, false, t0 + 400 * MS));
    StyleSnapshot peakSnap = tracker.recordAuthoritativeHit(
        new CombatHitSignal(charId, runId, false, 204, 800.0, true, false, false, false, true, t0 + 600 * MS));
    long lastHit = peakSnap.lastValidHitNanos();
    double scoreAtHit = peakSnap.currentScore();
    check(scoreAtHit >= 90.0, "expected high score before decay, got " + scoreAtHit);

    // At exactly 1500ms grace boundary -> zero decay.
    StyleSnapshot atGrace =
        tracker.snapshot(charId, runId, false, lastHit + StyleDirectorEngine.DECAY_GRACE_MS * MS);
    check(Math.abs(atGrace.currentScore() - scoreAtHit) < 1e-6,
        "score must not decay within 1500ms grace period");

    // 2000ms past 1500ms grace (total 3500ms) -> exact 2.0 * 12.0 = 24.0 drop.
    StyleSnapshot afterDecay =
        tracker.snapshot(charId, runId, false, lastHit + (StyleDirectorEngine.DECAY_GRACE_MS + 2000L) * MS);
    double expectedDecayed = Math.max(0.0, scoreAtHit - 2.0 * StyleDirectorEngine.DECAY_POINTS_PER_SEC);
    check(Math.abs(afterDecay.currentScore() - expectedDecayed) < 1e-6,
        "expected decayed score " + expectedDecayed + ", got " + afterDecay.currentScore());
    check(afterDecay.peakScore() == scoreAtHit, "peakScore must remain intact after decay");
    check(afterDecay.peakRank() == peakSnap.peakRank(), "peakRank must remain intact after decay");

    // Long idle decays to 0.0 (D) and resets active chain on next hit.
    StyleSnapshot fullyDecayed = tracker.snapshot(charId, runId, false, lastHit + 20_000L * MS);
    check(fullyDecayed.currentScore() == 0.0 && fullyDecayed.currentRank() == StyleRank.D,
        "long idle must decay to 0.0 / D");
  }

  private static void verifyDamageDropNoHitResetAndRecovery() {
    var tracker = new L023AuthoritativeStyleTracker();
    long charId = 3003L;
    String runId = "run-damage-01";
    long t = 100_000L * MS;

    tracker.recordEvent(charId, runId, false, StyleEventType.BASIC_ATTACK, 1, t);
    tracker.recordEvent(charId, runId, false, StyleEventType.SKILL_HIT, 301, t + 150 * MS);
    tracker.recordEvent(charId, runId, false, StyleEventType.TOUGHNESS_BREAK, 302, t + 300 * MS);
    tracker.recordEvent(charId, runId, false, StyleEventType.PERFECT_PARRY, 303, t + 450 * MS);
    StyleSnapshot beforeHit =
        tracker.recordEvent(charId, runId, false, StyleEventType.EX_SKILL, 304, t + 600 * MS);
    check(beforeHit.currentRank() == StyleRank.SSS, "expected SSS before taking damage, got " + beforeHit.currentRank());
    check(beforeHit.noHitIntact(), "noHitIntact should be true before damage");
    check(beforeHit.comboCount() == 5, "comboCount should be 5 before damage");

    StyleSnapshot afterHit = tracker.recordPlayerDamaged(charId, runId, false, 30.0, t + 800 * MS);
    check(afterHit.currentScore() <= beforeHit.currentScore() - 29.9,
        "player damage must sharply drop score: before=" + beforeHit.currentScore() + " after=" + afterHit.currentScore());
    check(afterHit.currentRank().ordinal() < beforeHit.currentRank().ordinal(),
        "player damage must drop rank");
    check(!afterHit.noHitIntact(), "noHitIntact must become false permanently after damage");
    check(afterHit.comboCount() == 0, "active combo must reset to 0 on damage");
    check(afterHit.peakRank() == StyleRank.SSS, "historical peakRank must be preserved");

    // Subsequent diverse hit recovers smoothly without teleporting back to 100 immediately.
    StyleSnapshot recovered =
        tracker.recordEvent(charId, runId, false, StyleEventType.PERFECT_EVADE, 305, t + 1000 * MS);
    check(recovered.currentScore() > afterHit.currentScore(),
        "diverse hit after damage should rebuild score");
    check(!recovered.noHitIntact(), "noHitIntact must stay false even after recovery");
  }

  private static void verifyExitCrossMapAndRunSwitchCleanup() {
    var tracker = new L023AuthoritativeStyleTracker();
    long charId = 4004L;
    long t = 200_000L * MS;

    tracker.recordEvent(charId, "run-A", false, StyleEventType.SKILL_HIT, 401, t);
    tracker.recordEvent(charId, "run-A", false, StyleEventType.TOUGHNESS_BREAK, 402, t + 100 * MS);
    tracker.recordEvent(charId, "run-A", false, StyleEventType.EX_SKILL, 403, t + 200 * MS);
    tracker.recordEvent(charId, "run-A", false, StyleEventType.PERFECT_PARRY, 404, t + 300 * MS);
    StyleSnapshot runA = tracker.snapshot(charId, "run-A", false, t + 400 * MS);
    check(runA.peakRank() == StyleRank.SSS, "run-A should reach SSS");

    // Entering a new dungeon runId automatically purges run-A so SSS never leaks across runs.
    StyleSnapshot runB = tracker.recordEvent(charId, "run-B", false, StyleEventType.BASIC_ATTACK, 1, t + 500 * MS);
    check(runB.currentRank() == StyleRank.D && runB.peakRank() == StyleRank.D,
        "new run-B must not inherit run-A SSS");
    check(!tracker.snapshot(charId, "run-A", false, t + 600 * MS).validRun(),
        "old run-A must be evicted on run switch");

    // One-click clear on exit / cross-map / disconnect.
    tracker.clearCharacter(charId);
    check(!tracker.snapshot(charId, "run-B", false, t + 700 * MS).validRun(),
        "clearCharacter must purge active run state");
    check(tracker.trackedRunCount() == 0, "trackedRunCount must be 0 after cleanup");
  }

  private static void verifySettlementArbitrationWireCompatAndIdempotency() {
    var tracker = new L023AuthoritativeStyleTracker();
    var bridge = new L023StyleSettlementBridge(tracker);
    long charId = 5005L;
    String runId = "run-settle-01";
    long t = 300_000L * MS;

    tracker.recordEvent(charId, runId, false, StyleEventType.SKILL_HIT, 501, t);
    tracker.recordEvent(charId, runId, false, StyleEventType.AIRBORNE_FOLLOWUP, 502, t + 150 * MS);
    tracker.recordEvent(charId, runId, false, StyleEventType.TOUGHNESS_BREAK, 503, t + 300 * MS);
    tracker.recordEvent(charId, runId, false, StyleEventType.PERFECT_EVADE, 504, t + 450 * MS);
    tracker.recordEvent(charId, runId, false, StyleEventType.EX_SKILL, 505, t + 600 * MS);

    RunMetrics.Snapshot metrics = new RunMetrics.Snapshot(12L, 0L, 0L, 120L, "SS", "SS");
    SettlementVerdict first = bridge.arbitrate(charId, runId, false, metrics, t + 5000 * MS);
    check(first.validRun(), "settlement verdict should be valid");
    check(!first.duplicateSettlement(), "first settlement must not be marked duplicate");
    check(first.authoritativeRank() == StyleRank.SSS,
        "authoritative rank should be SSS, got " + first.authoritativeRank());
    check("SSS".equals(first.economyTier()), "economyTier should be SSS");
    check("SS".equals(first.wireGrade()),
        "wireGrade must map SSS -> SS for StageSettlementCodec compatibility, got " + first.wireGrade());
    check(first.noHitBonusApplied(), "noHitBonusApplied should be true for zero-hit run");
    check(first.peakCombo() == 5, "peakCombo should be 5");
    check(first.finalScore() > metrics.score(), "finalScore should include authoritative style + no-hit bonus");

    // Duplicate settlement request for the same runId returns frozen verdict even after damage.
    tracker.recordPlayerDamaged(charId, runId, false, 40.0, t + 6000 * MS);
    SettlementVerdict second = bridge.arbitrate(charId, runId, false, metrics, t + 7000 * MS);
    check(second.duplicateSettlement(), "second settlement for same runId must be marked duplicate");
    check(second.authoritativeRank() == first.authoritativeRank(), "frozen rank must not change");
    check(second.finalScore() == first.finalScore(), "frozen finalScore must not change");
    check(second.noHitBonusApplied() == first.noHitBonusApplied(), "frozen noHitBonus must not change");
  }

  private static void verifyEdgeCasesAndRollbackSwitch() {
    var tracker = new L023AuthoritativeStyleTracker();
    var bridge = new L023StyleSettlementBridge(tracker);
    long t = 400_000L * MS;

    // Empty/null runId and town session (villageEntry == true) return conservative D / 0.0.
    StyleSnapshot nullRun = tracker.recordEvent(6006L, null, false, StyleEventType.EX_SKILL, 601, t);
    StyleSnapshot blankRun = tracker.recordEvent(6006L, "   ", false, StyleEventType.EX_SKILL, 601, t);
    StyleSnapshot village = tracker.recordEvent(6006L, "town-run", true, StyleEventType.EX_SKILL, 601, t);
    check(!nullRun.validRun() && nullRun.currentRank() == StyleRank.D && nullRun.currentScore() == 0.0,
        "null runId must fallback to D / 0.0");
    check(!blankRun.validRun() && blankRun.currentRank() == StyleRank.D,
        "blank runId must fallback to D / 0.0");
    check(!village.validRun() && village.currentRank() == StyleRank.D,
        "villageEntry=true must fallback to D / 0.0");

    SettlementVerdict townVerdict = bridge.arbitrate(6006L, "town-run", true, null, t);
    check(!townVerdict.validRun() && townVerdict.authoritativeRank() == StyleRank.D
        && "D".equals(townVerdict.wireGrade()), "town settlement must fallback to D");

    // Non-positive or NaN damage is ignored.
    StyleSnapshot zeroDmg = tracker.recordAuthoritativeHit(
        new CombatHitSignal(6006L, "valid-run", false, 602, 0.0, true, true, true, true, true, t));
    check(!zeroDmg.validRun(), "zero damage hit must not create style state");

    // SkillCast.Contact skill code resolution.
    int basicCode = L023AuthoritativeStyleTracker.resolveSkillCode(null);
    int namedCode = L023AuthoritativeStyleTracker.resolveSkillCode(
        new SkillCast.Contact(1.5, "NONE", "SLASH", "Warrior_DoubleSlash", 1L, 0));
    check(basicCode == L023AuthoritativeStyleTracker.BASIC_ATTACK_SKILL_CODE, "null contact maps to basic code");
    check(namedCode > basicCode, "named skill maps to deterministic positive skill code");

    // Rollback switch -Djfzr.expansion.l023.enabled=false.
    try {
      System.setProperty(L023AuthoritativeStyleTracker.ENABLED_PROPERTY, "false");
      StyleSnapshot disabled = tracker.recordEvent(6007L, "disabled-run", false, StyleEventType.EX_SKILL, 605, t);
      check(!disabled.validRun() && disabled.currentRank() == StyleRank.D,
          "disabled tracker must return empty D snapshot");
      RunMetrics.Snapshot metrics = new RunMetrics.Snapshot(5L, 1L, 0L, 85L, "S", "S");
      SettlementVerdict fallback = bridge.arbitrate(6007L, "disabled-run", false, metrics, t);
      check(fallback.authoritativeRank() == StyleRank.S && "S".equals(fallback.wireGrade()),
          "disabled bridge must cleanly fall back to RunMetrics rank");
    } finally {
      System.clearProperty(L023AuthoritativeStyleTracker.ENABLED_PROPERTY);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
