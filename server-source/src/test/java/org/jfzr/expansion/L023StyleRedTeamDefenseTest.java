package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.RiskAuditRecord;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.SettlementResult;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.StyleRank;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.StyleSnapshot;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.ViolationType;
import org.jfzr.expansion.l023.L023StyleHitGate;
import org.jfzr.expansion.l023.L023StyleHitGate.HitAttempt;
import org.jfzr.expansion.l023.L023StyleHitGate.RejectReason;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;

/**
 * 确定性红队攻防回归套件：覆盖 4 类外挂攻击向量、跨图强清零、网络抖动容忍带与风控回调降级。
 */
public final class L023StyleRedTeamDefenseTest {
  private static int checks;

  private static void check(boolean ok, String message) {
    checks++;
    if (!ok) {
      throw new AssertionError("L023 断言失败: " + message);
    }
  }

  private static HitAttempt validHit(
      int target, int skillId, long cooldownMs, long timeMs, long castId, int segment, boolean basic) {
    return new HitAttempt(
        100, target, 1000.0, false, false, 250.0, skillId, cooldownMs, timeMs, castId, segment, basic);
  }

  private static void testRedTeam1FakeComboAndSssSelfReport() {
    List<RiskAuditRecord> reported = new ArrayList<>();
    var engine = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    List<FairPlayEnforcementEngine.Decision> decisions = new ArrayList<>();
    var engineSink = L023StyleAntiCheatGuard.fairPlayEngineSink(engine, decisions::add);
    var guard =
        new L023StyleAntiCheatGuard(
            record -> {
              reported.add(record);
              engineSink.accept(record);
            });

    long charId = 1001L;
    String runId = "run-fake-combo";
    // 玩家真实仅打出 2 次平 A（权威连击 2、段位 D）
    var hit1 = guard.recordAuthoritativeHit(charId, runId, validHit(201, 0, 0L, 1000L, 1L, 0, true), 1000L);
    var hit2 = guard.recordAuthoritativeHit(charId, runId, validHit(201, 0, 0L, 1200L, 2L, 0, true), 1200L);
    check(hit1.gateResult().accepted() && hit2.gateResult().accepted(), "两次合法平 A 应通过门禁");
    double expectedScore = hit2.snapshot().currentScore();
    check(hit2.snapshot().maxCombo() == 2 && hit2.snapshot().peakRank() == StyleRank.D, "权威基线应为 2 连击/D");

    // 红队攻击 1：客户端自报 999 连击 / SSS，与 9999 连击 / SSS
    SettlementResult r1 = guard.reconcileClientReport(charId, runId, 999, StyleRank.SSS, 1300L, 1300L);
    SettlementResult r2 = guard.reconcileClientReport(charId, runId, 9999, StyleRank.SSS, 1400L, 1400L);
    check(r1.divergenceDetected() && r2.divergenceDetected(), "假连击/SSS 背离拦截率应为 100%");
    check(r1.authoritative().maxCombo() == 2 && r1.authoritative().peakRank() == StyleRank.D, "结算必须强制采用服务端权威值");
    check(Double.compare(r2.authoritative().currentScore(), expectedScore) == 0, "评分误差必须为 0");
    check(reported.size() == 2, "假连击背离风控上报计数应精确为 2");
    check(reported.get(0).violationType() == ViolationType.FAKE_COMBO_OR_RANK_DIVERGENCE, "违背类型应为假连击背离");
    check(reported.get(0).signal().kind() == Signal.Kind.SEQUENCE, "风控信号类别应为 SEQUENCE");
    check(decisions.size() == 2 && decisions.get(1).score() > 0.0, "FairPlayEnforcementEngine 应正常累进风险分");
  }

  private static void testRedTeam2CorpseDummyAndZeroDamageGraceRefresh() {
    List<RiskAuditRecord> reported = new ArrayList<>();
    var guard = new L023StyleAntiCheatGuard(reported::add);
    long charId = 1002L;
    String runId = "run-corpse-zero";

    var base = guard.recordAuthoritativeHit(charId, runId, validHit(301, 10, 500L, 1000L, 1L, 0, false), 1000L);
    check(base.gateResult().accepted(), "初始合法命中应通过");
    long initialDeadline = base.gateResult().graceDeadlineMs();
    double initialScore = base.snapshot().currentScore();
    check(initialDeadline == 1000L + L023StyleHitGate.DECAY_GRACE_MS, "初始 1500ms 衰减宽限期应精确对齐");

    // 红队攻击 2：死尸鞭尸、已销毁目标、无敌/试用木桩、零伤/负伤/NaN 空挥，共 10 次轰炸尝试续杯
    HitAttempt[] attacks =
        new HitAttempt[] {
          new HitAttempt(100, 301, 0.0, false, false, 200.0, 0, 0L, 1800L, 2L, 0, true),
          new HitAttempt(100, 301, -50.0, false, false, 200.0, 0, 0L, 1850L, 3L, 0, true),
          new HitAttempt(100, 301, 100.0, true, false, 200.0, 0, 0L, 1900L, 4L, 0, true),
          new HitAttempt(100, 302, 500.0, false, true, 200.0, 0, 0L, 1950L, 5L, 0, true),
          new HitAttempt(100, 303, 500.0, false, false, 0.0, 0, 0L, 2000L, 6L, 0, true),
          new HitAttempt(100, 303, 500.0, false, false, -10.0, 0, 0L, 2050L, 7L, 0, true),
          new HitAttempt(100, 303, 500.0, false, false, Double.NaN, 0, 0L, 2100L, 8L, 0, true),
          new HitAttempt(100, 303, 500.0, false, false, Double.POSITIVE_INFINITY, 0, 0L, 2150L, 9L, 0, true),
          new HitAttempt(100, 301, 0.0, true, false, 200.0, 0, 0L, 2200L, 10L, 0, true),
          new HitAttempt(100, 302, 500.0, false, true, 200.0, 0, 0L, 2250L, 11L, 0, true)
        };
    int blocked = 0;
    for (HitAttempt attack : attacks) {
      var eval = guard.recordAuthoritativeHit(charId, runId, attack, attack.eventTimeMs());
      if (!eval.gateResult().accepted()) {
        blocked++;
      }
      check(eval.gateResult().graceDeadlineMs() == initialDeadline, "非法命中绝不可续杯 1500ms 宽限期");
      check(Double.compare(eval.snapshot().currentScore(), initialScore) == 0, "非法命中评分误差必须为 0");
      check(eval.snapshot().authoritativeCombo() == 1, "非法命中不得增加权威连击");
    }
    check(blocked == attacks.length, "死尸/木桩/零伤空挥拦截率必须为 100%");
    check(reported.size() == 2, "10 次高频轰炸按 5 次阈值应精确上报 2 次风控事件");
    check(reported.get(0).violationType() == ViolationType.CORPSE_OR_DUMMY_BOMBING, "违背类型应为死尸/木桩轰炸");
    check(reported.get(0).signal().kind() == Signal.Kind.RATE, "风控信号类别应为 RATE");
  }

  private static void testRedTeam3SingleSkillNoCooldownMacro() {
    List<RiskAuditRecord> reported = new ArrayList<>();
    var guard = new L023StyleAntiCheatGuard(reported::add);
    long charId = 1003L;
    String runId = "run-nocd-macro";

    // 技能 5001 权威冷却 3000ms，首击与同一次施法的多段命中（castId=10, segment=0,1）合法
    var first = guard.recordAuthoritativeHit(charId, runId, validHit(401, 5001, 3000L, 1000L, 10L, 0, false), 1000L);
    var seg2 = guard.recordAuthoritativeHit(charId, runId, validHit(401, 5001, 3000L, 1050L, 10L, 1, false), 1050L);
    var dupSeg = guard.recordAuthoritativeHit(charId, runId, validHit(401, 5001, 3000L, 1060L, 10L, 1, false), 1060L);
    check(first.gateResult().accepted() && seg2.gateResult().accepted(), "同一次合法施法不同命中段应通过");
    check(!dupSeg.gateResult().accepted()
        && dupSeg.gateResult().rejectReason() == RejectReason.DUPLICATE_OR_INVALID_CONTACT,
        "重复 castId+segment 必须被 HitFeedbackValidator 拦截");

    double baselineScore = seg2.snapshot().currentScore();
    long baselineDeadline = seg2.gateResult().graceDeadlineMs();

    // 红队攻击 3：无 CD 宏在冷却期内狂发 9 次新施法
    int macroBlocked = 0;
    for (int i = 0; i < 9; i++) {
      long t = 1200L + i * 100L;
      var eval = guard.recordAuthoritativeHit(charId, runId, validHit(401, 5001, 3000L, t, 20L + i, 0, false), t);
      if (!eval.gateResult().accepted() && eval.gateResult().rejectReason() == RejectReason.COOLDOWN_VIOLATION) {
        macroBlocked++;
      }
      check(Double.compare(eval.snapshot().currentScore(), baselineScore) == 0, "无 CD 宏评分误差必须为 0");
      check(eval.gateResult().graceDeadlineMs() == baselineDeadline, "无 CD 宏不得续杯宽限期");
    }
    check(macroBlocked == 9, "单技能无 CD 宏拦截率必须为 100%");
    check(reported.size() == 3, "9 次无 CD 宏按 3 次阈值应精确上报 3 次风控事件");
    check(reported.get(0).violationType() == ViolationType.COOLDOWN_MACRO_SPAM, "违背类型应为无 CD 宏");
    check(reported.get(0).signal().kind() == Signal.Kind.COOLDOWN, "风控信号类别应为 COOLDOWN");

    // 冷却期结束后（t=4000ms）再次正常释放应恢复通过
    var afterCd = guard.recordAuthoritativeHit(charId, runId, validHit(401, 5001, 3000L, 4000L, 99L, 0, false), 4000L);
    check(afterCd.gateResult().accepted(), "合法冷却结束后技能释放应重新通过");
  }

  private static void testRedTeam4BackwardAndFutureTimestampAttacks() {
    List<RiskAuditRecord> reported = new ArrayList<>();
    var guard = new L023StyleAntiCheatGuard(reported::add);
    long charId = 1004L;
    String runId = "run-clock-attack";

    var valid = guard.recordAuthoritativeHit(charId, runId, validHit(501, 1, 0L, 5000L, 1L, 0, true), 5000L);
    check(valid.gateResult().accepted(), "基准时钟命中应通过");
    double baseScore = valid.snapshot().currentScore();

    // 红队攻击 4：命中层时钟回拨与未来时间戳
    var rollback = guard.recordAuthoritativeHit(charId, runId, validHit(501, 1, 0L, 4000L, 2L, 0, true), 5100L);
    var future = guard.recordAuthoritativeHit(charId, runId, validHit(501, 1, 0L, 50_000L, 3L, 0, true), 5200L);
    check(!rollback.gateResult().accepted() && rollback.gateResult().rejectReason() == RejectReason.CLOCK_ROLLBACK,
        "倒退时间戳命中必须拦截");
    check(!future.gateResult().accepted() && future.gateResult().rejectReason() == RejectReason.CLOCK_FUTURE,
        "未来时间戳命中必须拦截");
    check(Double.compare(future.snapshot().currentScore(), baseScore) == 0, "时间戳攻击评分误差必须为 0");

    // 客户端上报层时钟回拨与未来时间戳
    SettlementResult okReport = guard.reconcileClientReport(charId, runId, 1, StyleRank.D, 5300L, 5300L);
    check(!okReport.clockAnomalyDetected(), "正常递增客户端时间戳不应误报");
    SettlementResult backReport = guard.reconcileClientReport(charId, runId, 1, StyleRank.D, 4900L, 5400L);
    SettlementResult futureReport = guard.reconcileClientReport(charId, runId, 1, StyleRank.D, 90_000L, 5500L);
    check(backReport.clockAnomalyDetected() && futureReport.clockAnomalyDetected(), "上报层时钟攻击必须 100% 捕获");
    check(reported.size() == 4, "4 次时钟异常应精确上报 4 次风控事件");
    for (RiskAuditRecord rec : reported) {
      check(rec.violationType() == ViolationType.CLOCK_ANOMALY && rec.signal().kind() == Signal.Kind.CLOCK,
          "时钟异常风控信号类别必须为 CLOCK");
    }
  }

  private static void testCrossStageHardResetAndNoSssInheritance() {
    var guard = new L023StyleAntiCheatGuard();
    long charId = 1005L;
    String runA = "stage-run-A";
    String runB = "stage-run-B";

    // 在副本 A 连续不同技能打满至 SSS
    long t = 1000L;
    for (int i = 0; i < 40; i++) {
      int skillId = 100 + (i % 8);
      var eval = guard.recordAuthoritativeHit(charId, runA, validHit(601, skillId, 0L, t, 100L + i, 0, false), t);
      check(eval.gateResult().accepted(), "副本 A 合法连击应通过");
      t += 120L;
    }
    guard.recordPlayerDamaged(charId, runA);
    StyleSnapshot beforeLeave = guard.snapshot(charId, runA);
    check(beforeLeave.peakRank() == StyleRank.SSS && !beforeLeave.noDamageIntact(), "离图前应已达 SSS 且记录受击");

    // 退图/跨图调用强清零钩子
    guard.onStageLeaveOrTransfer(charId, runA);
    StyleSnapshot afterLeave = guard.snapshot(charId, runA);
    check(afterLeave.currentScore() == 0.0 && afterLeave.peakScore() == 0.0, "退图后当前分与巅峰分必须清零");
    check(afterLeave.authoritativeCombo() == 0 && afterLeave.maxCombo() == 0, "退图后连击与最大连击必须清零");
    check(afterLeave.peakRank() == StyleRank.D && afterLeave.recentSkillWindowSize() == 0, "退图后段位与滑窗必须清零");
    check(afterLeave.noDamageIntact(), "退图后无伤状态必须重置");

    // 跨图进入副本 B，验证绝不继承 SSS
    StyleSnapshot runBSnap = guard.snapshot(charId, runB);
    check(runBSnap.peakRank() == StyleRank.D && runBSnap.maxCombo() == 0, "副本 B 不得继承副本 A 的 SSS");

    // 验证角色级切角色清理覆盖所有残留副本
    guard.recordAuthoritativeHit(charId, runB, validHit(602, 1, 0L, 1000L, 1L, 0, true), 1000L);
    guard.onStageLeaveOrTransfer(charId);
    check(guard.snapshot(charId, runB).maxCombo() == 0, "角色级切换清理必须清零残留副本状态");
  }

  private static void testJitterToleranceAndCallbackGracefulDegradation() {
    AtomicInteger callbackAttempts = new AtomicInteger();
    var guard =
        new L023StyleAntiCheatGuard(
            record -> {
              callbackAttempts.incrementAndGet();
              throw new IllegalStateException("simulated database unavailable");
            });

    long charId = 1006L;
    String runId = "run-jitter-and-fallback";
    for (int i = 0; i < 4; i++) {
      long t = 1000L + i * 150L;
      guard.recordAuthoritativeHit(charId, runId, validHit(701, i + 1, 0L, t, i + 1L, 0, false), t);
    }

    // 高延迟玩家客户端多显示 2 连击、段位相差 1 档，在容忍带内不触发风控误杀
    SettlementResult jitter = guard.reconcileClientReport(charId, runId, 6, StyleRank.B, 1600L, 1600L);
    check(!jitter.divergenceDetected(), "1~3 连击轻微网络抖动不得误报风控");
    check(jitter.authoritative().maxCombo() == 4, "抖动容忍时结算仍以服务端权威值为准");
    check(guard.memoryAuditCount() == 0 && callbackAttempts.get() == 0, "容忍带内不应写入审计记录");

    // 触发真实作弊背离且风控回调抛异常时，必须优雅降级为内存审计记录而不抛出异常
    SettlementResult cheat = guard.reconcileClientReport(charId, runId, 999, StyleRank.SSS, 1700L, 1700L);
    check(cheat.divergenceDetected(), "作弊背离必须被检测");
    check(callbackAttempts.get() == 1, "风控回调应被尝试调用一次");
    check(guard.memoryAuditCount() == 1, "回调异常时必须优雅降级保存至内存审计账本");
  }

  public static void main(String[] args) {
    testRedTeam1FakeComboAndSssSelfReport();
    testRedTeam2CorpseDummyAndZeroDamageGraceRefresh();
    testRedTeam3SingleSkillNoCooldownMacro();
    testRedTeam4BackwardAndFutureTimestampAttacks();
    testCrossStageHardResetAndNoSssInheritance();
    testJitterToleranceAndCallbackGracefulDegradation();
    System.out.println("L023StyleRedTeamDefenseTest PASS (" + checks + " checks)");
  }
}
