// 【模块职责】L057 实弹回归测试，复现 N05 并验证长违规窗快照往返、低危淘汰保护、原子重置与旧版快照兼容。
// 【上游入口与下游输出】直接驱动 FairPlayEnforcementEngine 与 L057_RiskWindowLifecycleGuard，零数据库依赖，断言失败抛 AssertionError。
// 【线程模型与不变量】单线程确定性虚拟时钟执行；验证 QUARANTINE 100% 保留、停歇 15 分钟不误判低危、reset 后 100% 清零。
// 【安全修改指南（供人类与轻量 AI 阅读）】先跑 python3 server-source/build.py，再以 javac/java 运行本类 main()。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Decision;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Policy;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L057_RiskWindowLifecycleGuard;
import org.jfzr.redteam.guards.L057_RiskWindowLifecycleGuard.DecodedWindowPayload;
import org.jfzr.redteam.guards.L057_RiskWindowLifecycleGuard.ExtendedRiskSnapshot;
import org.jfzr.redteam.guards.L057_RiskWindowLifecycleGuard.LongViolationEntry;

/** Live regression test suite for N05 and {@link L057_RiskWindowLifecycleGuard}. */
public final class L057_LongWindowLifecycleTest {
  private static final long OWNER_ID = 10057L;
  private static final long MINUTE_MS = 60L * 1000L;
  private static final long BASE_TIME_MS = 1_700_000_000_000L;

  private L057_LongWindowLifecycleTest() {}

  public static void main(String[] args) throws Exception {
    testN05BaselineBugReproduction();
    testExtendedSnapshotRoundTripPreservesQuarantineAndSuspend();
    testLowRiskEvictionProtectsHighLongWindowAfterShortWindowExpiry();
    testResetAllWindowsCompletelyClearsBothWindows();
    testLegacySnapshotCompatibilityAndSixtyMinutePruning();
    System.out.println("PASS: L057_LongWindowLifecycleTest (all 5 suites verified)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Signal dripSignal(int weight) {
    return new Signal(Signal.Kind.SPEED, weight, 2.0, 1.0, false);
  }

  /**
   * Builds a drip-cheating engine that reaches QUARANTINE via 60-minute long window (8 * 60 = 480)
   * while keeping short-window count below quarantineViolationCap (6).
   */
  private static long driveDripToQuarantine(FairPlayEnforcementEngine engine, long startMs) {
    long t = startMs;
    Decision last = null;
    for (int i = 0; i < 8; i++) {
      t += 4L * MINUTE_MS;
      last = engine.assess(OWNER_ID, t, dripSignal(60));
    }
    check(last != null && last.grade() == Grade.QUARANTINE, "drip 8x60=480 必须触发 QUARANTINE");
    return t;
  }

  /**
   * 1) 复现 N05 基线缺陷：
   *    - 原生 snapshot()->restore() 丢失 longViolationWindow，后续小额违规降级为 PASS；
   *    - 原生 reset() 漏清 longViolationWindow，重置后小额违规立即重触发 QUARANTINE。
   */
  private static void testN05BaselineBugReproduction() throws Exception {
    Policy policy = Policy.standard();
    FairPlayEnforcementEngine orig = new FairPlayEnforcementEngine(policy);
    long lastAt = driveDripToQuarantine(orig, BASE_TIME_MS);

    // Invoke package-private snapshot() and restore() via reflection to reproduce N05 baseline.
    Method snapshotMethod = FairPlayEnforcementEngine.class.getDeclaredMethod("snapshot");
    snapshotMethod.setAccessible(true);
    Object rawSnap = snapshotMethod.invoke(orig);

    Method snapAt = rawSnap.getClass().getDeclaredMethod("at");
    Method snapScore = rawSnap.getClass().getDeclaredMethod("score");
    Method snapTs = rawSnap.getClass().getDeclaredMethod("violationTimestamps");
    snapAt.setAccessible(true);
    snapScore.setAccessible(true);
    snapTs.setAccessible(true);

    FairPlayEnforcementEngine restored = new FairPlayEnforcementEngine(policy);
    Method restoreMethod =
        FairPlayEnforcementEngine.class.getDeclaredMethod(
            "restore", long.class, double.class, List.class);
    restoreMethod.setAccessible(true);
    restoreMethod.invoke(
        restored, snapAt.invoke(rawSnap), snapScore.invoke(rawSnap), snapTs.invoke(rawSnap));

    // Rest 16 minutes so short 15-min window expires, while 60-min long window should still hold.
    long probeAt = lastAt + 16L * MINUTE_MS;
    Decision afterRestore = restored.assess(OWNER_ID, probeAt, dripSignal(10));
    check(
        afterRestore.grade() == Grade.PASS,
        "N05 基线复现：原版 snapshot/restore 丢失长窗后应降级为 PASS，实际=" + afterRestore.grade());

    // Stock reset() leaks longViolationWindow.
    orig.reset();
    Decision afterStockReset = orig.assess(OWNER_ID, lastAt + 1000L, dripSignal(10));
    check(
        afterStockReset.grade() == Grade.QUARANTINE,
        "N05 基线复现：原版 reset() 漏清长窗导致小额违规立即 QUARANTINE，实际="
            + afterStockReset.grade());
  }

  /**
   * 2) 扩展快照 snapshot()->encode->decode->restore() 往返 100% 保留 QUARANTINE 与 AUTO_SUSPEND。
   */
  private static void testExtendedSnapshotRoundTripPreservesQuarantineAndSuspend() {
    Policy policy = Policy.standard();
    FairPlayEnforcementEngine orig = new FairPlayEnforcementEngine(policy);
    long lastAt = driveDripToQuarantine(orig, BASE_TIME_MS);

    ExtendedRiskSnapshot captured = L057_RiskWindowLifecycleGuard.captureExtendedSnapshot(orig);
    check(captured.longViolationEntries().size() == 8, "扩展快照必须包含 8 条长窗记录");
    check(captured.totalLongWeight() >= 480.0, "长窗总权重必须 >= 480");

    // Round-trip through full snapshot codec.
    String encodedFull = L057_RiskWindowLifecycleGuard.encodeExtendedSnapshot(captured);
    ExtendedRiskSnapshot decodedFull =
        L057_RiskWindowLifecycleGuard.decodeExtendedSnapshot(encodedFull);

    FairPlayEnforcementEngine restoredFull = new FairPlayEnforcementEngine(policy);
    L057_RiskWindowLifecycleGuard.restoreExtendedSnapshot(restoredFull, decodedFull);

    long after16Min = lastAt + 16L * MINUTE_MS;
    Decision probeFull = restoredFull.assess(OWNER_ID, after16Min, dripSignal(10));
    check(
        probeFull.grade() == Grade.QUARANTINE,
        "全量扩展快照恢复后 16 分钟再触发小额违规必须保持 QUARANTINE，实际=" + probeFull.grade());

    // Round-trip through FairPlayRiskRegistry-compatible violation_window_csv v2 payload.
    String dbPayload =
        L057_RiskWindowLifecycleGuard.encodeWindowPayload(
            captured.shortViolationTimestamps(), captured.longViolationEntries());
    DecodedWindowPayload decodedDb = L057_RiskWindowLifecycleGuard.decodeWindowPayload(dbPayload);
    ExtendedRiskSnapshot rebuiltFromDb =
        new ExtendedRiskSnapshot(
            captured.at(),
            captured.score(),
            decodedDb.shortTimestamps(),
            decodedDb.longEntries());

    FairPlayEnforcementEngine restoredDb = new FairPlayEnforcementEngine(policy);
    L057_RiskWindowLifecycleGuard.restoreExtendedSnapshot(restoredDb, rebuiltFromDb);
    Decision probeDb = restoredDb.assess(OWNER_ID, after16Min, dripSignal(10));
    check(
        probeDb.grade() == Grade.QUARANTINE,
        "DB v2 负载恢复后 16 分钟再触发小额违规必须保持 QUARANTINE，实际=" + probeDb.grade());

    // Verify AUTO_SUSPEND (>= 900) preservation as well.
    FairPlayEnforcementEngine highEngine = new FairPlayEnforcementEngine(policy);
    long t = BASE_TIME_MS;
    for (int i = 0; i < 15; i++) {
      t += 2L * MINUTE_MS;
      highEngine.assess(OWNER_ID, t, dripSignal(60));
    }
    ExtendedRiskSnapshot highSnap =
        L057_RiskWindowLifecycleGuard.captureExtendedSnapshot(highEngine);
    FairPlayEnforcementEngine restoredHigh = new FairPlayEnforcementEngine(policy);
    L057_RiskWindowLifecycleGuard.restoreExtendedSnapshot(restoredHigh, highSnap);
    Decision highProbe = restoredHigh.assess(OWNER_ID, t + 16L * MINUTE_MS, dripSignal(5));
    check(
        highProbe.grade() == Grade.AUTO_SUSPEND,
        "AUTO_SUSPEND 扩展快照恢复后必须保持 AUTO_SUSPEND，实际=" + highProbe.grade());
  }

  /**
   * 3) 停歇 15 分钟短窗过期但 60 分钟长窗权重 >= 480 时，isTrulyLowRisk 必须返回 false；
   *    超过 60 分钟长窗自然过期且分数衰减后，才允许返回 true。
   */
  private static void testLowRiskEvictionProtectsHighLongWindowAfterShortWindowExpiry() {
    check(!L057_RiskWindowLifecycleGuard.isTrulyLowRisk(0.0, 0, 480.0), "长窗权重>=480 绝非低危");
    check(!L057_RiskWindowLifecycleGuard.isTrulyLowRisk(0.0, 0, 1.0), "长窗权重>0 绝非低危");
    check(!L057_RiskWindowLifecycleGuard.isTrulyLowRisk(0.0, 1, 0.0), "短窗计数>0 绝非低危");
    check(!L057_RiskWindowLifecycleGuard.isTrulyLowRisk(5.0, 0, 0.0), "分数>0 绝非低危");
    check(!L057_RiskWindowLifecycleGuard.isTrulyLowRisk(Double.NaN, 0, 0.0), "NaN 分数必须 fail-closed");
    check(!L057_RiskWindowLifecycleGuard.isTrulyLowRisk(0.0, 0, Double.POSITIVE_INFINITY), "Inf 权重必须 fail-closed");
    check(L057_RiskWindowLifecycleGuard.isTrulyLowRisk(0.0, 0, 0.0), "全归零才为低危");

    Policy policy = Policy.standard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(policy);
    long lastAt = driveDripToQuarantine(engine, BASE_TIME_MS);
    ExtendedRiskSnapshot snap = L057_RiskWindowLifecycleGuard.captureExtendedSnapshot(engine);

    long after16Min = lastAt + 16L * MINUTE_MS;
    check(!snap.hasActiveShortViolations(after16Min, policy.windowMs()), "16 分钟后短窗应已过期");
    check(snap.hasActiveLongViolations(after16Min), "16 分钟后 60 分钟长窗仍活跃");
    check(snap.activeLongWeight(after16Min) >= 480.0, "16 分钟后活跃长窗权重应仍 >= 480");
    check(
        L057_RiskWindowLifecycleGuard.hasActiveViolations(snap, after16Min, policy.windowMs()),
        "hasActiveViolations 必须检出活跃长窗");
    check(
        !L057_RiskWindowLifecycleGuard.isTrulyLowRisk(snap, after16Min, policy),
        "停歇 16 分钟高长窗账号 snapshot 不可被判为低危");
    check(
        !L057_RiskWindowLifecycleGuard.isTrulyLowRisk(engine, after16Min),
        "停歇 16 分钟高长窗账号 engine 不可被判为低危");

    long after61Min = lastAt + 61L * MINUTE_MS;
    check(
        L057_RiskWindowLifecycleGuard.isTrulyLowRisk(snap, after61Min, policy),
        "停歇 61 分钟长短窗均过期且分数归零后应可判为低危");
    check(
        L057_RiskWindowLifecycleGuard.isTrulyLowRisk(engine, after61Min),
        "停歇 61 分钟 engine 应可判为低危");
  }

  /**
   * 4) resetAllWindows 原子清零长短双窗，后续小额权重返回 PASS。
   */
  private static void testResetAllWindowsCompletelyClearsBothWindows() {
    ArrayDeque<Long> shortDeque = new ArrayDeque<>(List.of(100L, 200L));
    ArrayDeque<LongViolationEntry> longDeque =
        new ArrayDeque<>(List.of(new LongViolationEntry(100L, 480.0)));
    L057_RiskWindowLifecycleGuard.resetAllWindows(shortDeque, longDeque);
    check(shortDeque.isEmpty() && longDeque.isEmpty(), "集合辅助 resetAllWindows 必须同时清空双窗");

    Policy policy = Policy.standard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(policy);
    long lastAt = driveDripToQuarantine(engine, BASE_TIME_MS);

    L057_RiskWindowLifecycleGuard.resetAllWindows(engine);
    ExtendedRiskSnapshot cleared = L057_RiskWindowLifecycleGuard.captureExtendedSnapshot(engine);
    check(cleared.at() == -1L, "重置后 at 必须为 -1");
    check(cleared.score() == 0.0, "重置后 score 必须为 0.0");
    check(cleared.shortViolationTimestamps().isEmpty(), "重置后短窗必须为空");
    check(cleared.longViolationEntries().isEmpty(), "重置后长窗必须为空");
    check(
        L057_RiskWindowLifecycleGuard.isTrulyLowRisk(engine, lastAt + 1000L),
        "重置后 isTrulyLowRisk 必须返回 true");

    Decision afterReset = engine.assess(OWNER_ID, lastAt + 1000L, dripSignal(10));
    check(
        afterReset.grade() == Grade.PASS,
        "resetAllWindows 后小额权重必须返回 PASS，实际=" + afterReset.grade());
  }

  /**
   * 5) 向后兼容旧版无长窗快照 + 恢复时自动裁剪超过 60 分钟的过期长窗条目与超容量裁剪。
   */
  private static void testLegacySnapshotCompatibilityAndSixtyMinutePruning() {
    // Legacy CSV without longViolationWindow.
    DecodedWindowPayload legacyCsv =
        L057_RiskWindowLifecycleGuard.decodeWindowPayload("1000,2000,bad,3000");
    check(legacyCsv.shortTimestamps().equals(List.of(1000L, 2000L, 3000L)), "旧版 CSV 短窗解码失败");
    check(legacyCsv.longEntries().isEmpty(), "旧版 CSV 长窗必须缺省为空列表");

    DecodedWindowPayload emptyPayload = L057_RiskWindowLifecycleGuard.decodeWindowPayload("");
    check(
        emptyPayload.shortTimestamps().isEmpty() && emptyPayload.longEntries().isEmpty(),
        "空负载必须解码为空双窗");

    DecodedWindowPayload nullPayload = L057_RiskWindowLifecycleGuard.decodeWindowPayload(null);
    check(
        nullPayload.shortTimestamps().isEmpty() && nullPayload.longEntries().isEmpty(),
        "null 负载必须解码为空双窗");

    // Legacy full snapshot without longViolationWindow segment.
    ExtendedRiskSnapshot legacySnap =
        L057_RiskWindowLifecycleGuard.decodeExtendedSnapshot("50000|42.5|49000,50000");
    check(legacySnap.at() == 50000L && legacySnap.score() == 42.5, "旧版快照头部解码失败");
    check(legacySnap.shortViolationTimestamps().size() == 2, "旧版快照短窗解码失败");
    check(legacySnap.longViolationEntries().isEmpty(), "旧版快照缺失长窗必须缺省为空列表");

    // Restore pruning: entries older than 60 min and future entries must be dropped.
    long restoredAt = BASE_TIME_MS + 120L * MINUTE_MS;
    List<LongViolationEntry> mixed = new ArrayList<>();
    mixed.add(new LongViolationEntry(restoredAt - 61L * MINUTE_MS, 500.0)); // expired (> 60m)
    mixed.add(new LongViolationEntry(restoredAt - 59L * MINUTE_MS, 200.0)); // valid
    mixed.add(new LongViolationEntry(restoredAt - 10L * MINUTE_MS, 150.0)); // valid
    mixed.add(new LongViolationEntry(restoredAt + 1L * MINUTE_MS, 400.0)); // future

    ExtendedRiskSnapshot dirtySnap =
        new ExtendedRiskSnapshot(restoredAt, 10.0, List.of(restoredAt - 20L * MINUTE_MS), mixed);
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());
    L057_RiskWindowLifecycleGuard.restoreExtendedSnapshot(engine, dirtySnap);

    ExtendedRiskSnapshot afterPrune = L057_RiskWindowLifecycleGuard.captureExtendedSnapshot(engine);
    check(afterPrune.shortViolationTimestamps().isEmpty(), "超 15 分钟短窗条目必须被自动裁剪");
    check(afterPrune.longViolationEntries().size() == 2, "仅 2 条有效长窗条目应被保留");
    check(afterPrune.totalLongWeight() == 350.0, "裁剪后长窗有效权重应为 350.0");

    // Capacity cap check: keeps most recent entries.
    List<LongViolationEntry> oversized = new ArrayList<>();
    for (int i = 0; i < 600; i++) {
      oversized.add(new LongViolationEntry(restoredAt - (600 - i) * 1000L, 1.0));
    }
    List<LongViolationEntry> capped =
        L057_RiskWindowLifecycleGuard.sanitizeLongEntries(
            restoredAt, oversized, L057_RiskWindowLifecycleGuard.LONG_WINDOW_MS, 512);
    check(capped.size() == 512, "超容量长窗必须截断至 512 条");
    check(capped.getFirst().atMs() == restoredAt - 512_000L, "截断必须保留最新的 512 条");
  }
}
