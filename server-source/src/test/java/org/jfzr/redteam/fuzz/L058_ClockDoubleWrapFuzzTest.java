// 【模块职责】验证 L058_ClockWrapMonotonicGuard 拦截 U32 双次回绕时钟加速绕过并保持单次回绕与乱序零误报。
// 【上游入口与下游输出】构造基线 MovementConsistencyValidator 与防御胶囊对照序列，输出实测断言日志。
// 【线程模型与不变量】单线程确定性种子运行；恶意二次回绕与高位重装 100% 硬拦截，合法 49.7 天跨零 0% 误报。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整回绕保护带或窗口常量后须同步复跑本测试全量 4 类场景。

package org.jfzr.redteam.fuzz;

import java.util.List;
import java.util.Random;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Bounds;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.redteam.guards.L058_ClockWrapMonotonicGuard;

public final class L058_ClockDoubleWrapFuzzTest {
  private static final long U32_WRAP_MOD = L058_ClockWrapMonotonicGuard.U32_WRAP_MOD;
  private static final long U32_WRAP_MARGIN_MS = L058_ClockWrapMonotonicGuard.U32_WRAP_MARGIN_MS;
  private static final long HIGH_BAND_START = L058_ClockWrapMonotonicGuard.HIGH_WRAP_BAND_START;
  private static final Authority DEFAULT_AUTH =
      new Authority(600.0, 1.0, 1.0, 200.0, 120.0, 1000L);
  private static final Bounds SAFE_BOUNDS =
      new Bounds(new Vec(-10_000.0, -1000.0, -10_000.0), new Vec(10_000.0, 1000.0, 10_000.0));

  private static int assertionCount = 0;

  private L058_ClockDoubleWrapFuzzTest() {}

  public static void main(String[] args) {
    testProbeClockDoubleWrapBypassAndGuardInterception();
    testOneLineWiringHooksBlockDoubleWrapAndHighReload();
    testLegitimateSingleU32WrapAndPreWrapReorder();
    testInWindowReorderJitterAndStageEntryReset();
    testMultiWindowBoundaryStressFuzz();
    System.out.println(
        "ALL L058_ClockDoubleWrapFuzzTest CHECKS PASSED (assertions=" + assertionCount + ")");
  }

  private static void check(boolean condition, String message) {
    assertionCount++;
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static MovementConsistencyValidator newBaselineValidator() {
    return new MovementConsistencyValidator(
        new ServerPhysicsWorld(false, List.of(), List.of(), false, e -> {}), SAFE_BOUNDS);
  }

  private static Signal observeBaseline(
      MovementConsistencyValidator validator, long at, long client, Transition transition) {
    return validator.observe(at, client, Vec.ZERO, 0.0, DEFAULT_AUTH, transition);
  }

  /**
   * 用例 (a)：复现 ProbeClockDoubleWrap（10x 加速 + 高位重装 + 二次回绕），
   * 对照基线 MovementConsistencyValidator 与 L058_ClockWrapMonotonicGuard。
   */
  private static void testProbeClockDoubleWrapBypassAndGuardInterception() {
    long startClient = U32_WRAP_MOD - 1000L;
    runBaselineControlGroup(startClient);
    runBaselineDoubleWrapBypass(startClient);
    runGuardInterception(startClient);
  }

  private static void runBaselineControlGroup(long startClient) {
    MovementConsistencyValidator control = newBaselineValidator();
    check(
        observeBaseline(control, 0L, startClient, Transition.STAGE_ENTRY).allowedEvent(),
        "对照组初始 STAGE_ENTRY 应放行");
    check(
        observeBaseline(control, 500L, 1000L, Transition.NONE).allowedEvent(),
        "对照组首次 U32 回绕应放行");
    for (int step = 1; step <= 11; step++) {
      long at = 500L + step * 500L;
      long client = 1000L + step * 5000L;
      Signal stepSignal = observeBaseline(control, at, client, Transition.NONE);
      if (at < 6000L) {
        check(stepSignal.allowedEvent(), "对照组窗口内 10x 推进尚未结算");
        continue;
      }
      check(
          stepSignal.kind() == Signal.Kind.CLOCK
              && stepSignal.hard()
              && stepSignal.weight() == 100
              && stepSignal.observed() > 9.0,
          "对照组 6s 结算应检出 10x 加速 CLOCK 硬信号，实际=" + stepSignal);
      System.out.println("[CONTROL-BASELINE] " + stepSignal);
    }
  }

  private static void runBaselineDoubleWrapBypass(long startClient) {
    MovementConsistencyValidator bypass = newBaselineValidator();
    check(
        observeBaseline(bypass, 0L, startClient, Transition.STAGE_ENTRY).allowedEvent(),
        "基线实验组 STAGE_ENTRY 应放行");
    check(
        observeBaseline(bypass, 500L, 1000L, Transition.NONE).allowedEvent(),
        "基线实验组首次回绕应放行");
    for (int step = 1; step <= 10; step++) {
      check(
          observeBaseline(bypass, 500L + step * 500L, 1000L + step * 5000L, Transition.NONE)
              .allowedEvent(),
          "基线实验组 10x 加速推进至 51,000ms");
    }
    check(
        observeBaseline(bypass, 5800L, U32_WRAP_MOD - 500L, Transition.NONE).allowedEvent(),
        "基线漏洞：高位重装 lastClient 未被拦截");
    Signal bypassClose = observeBaseline(bypass, 6000L, 500L, Transition.NONE);
    check(bypassClose.allowedEvent(), "基线漏洞复现：二次回绕抹除 55,000ms 加速并返回 Signal.OK");
    System.out.println("[EXPLOIT-BASELINE-BYPASS] " + bypassClose);
  }

  private static void runGuardInterception(long startClient) {
    L058_ClockWrapMonotonicGuard guard = new L058_ClockWrapMonotonicGuard();
    check(guard.observe(0L, startClient, Transition.STAGE_ENTRY).allowedEvent(), "胶囊初始放行");
    check(guard.observe(500L, 1000L, Transition.NONE).allowedEvent(), "胶囊首次合法回绕放行");
    for (int step = 1; step <= 10; step++) {
      check(
          guard.observe(500L + step * 500L, 1000L + step * 5000L, Transition.NONE).allowedEvent(),
          "胶囊窗口内正常累计 10x 样本");
    }
    long maxBeforeAttack = guard.windowMaxClient();
    long lastBeforeAttack = guard.lastClient();
    Signal reloadBlock = guard.observe(5800L, U32_WRAP_MOD - 500L, Transition.NONE);
    check(
        reloadBlock.kind() == Signal.Kind.CLOCK
            && reloadBlock.hard()
            && reloadBlock.weight() == 100,
        "胶囊必须硬拦截高位重装，实际=" + reloadBlock);
    check(guard.lastClient() == lastBeforeAttack, "高位重装绝不得污染 lastClient");
    check(guard.windowMaxClient() == maxBeforeAttack, "高位重装绝不得改写 windowMaxClient");

    Signal postAttackRollback = guard.observe(6000L, 500L, Transition.NONE);
    check(
        !postAttackRollback.allowedEvent() && postAttackRollback.kind() == Signal.Kind.CLOCK,
        "忽略拦截后续低位包亦不得放行，实际=" + postAttackRollback);
    System.out.println("[GUARD-BLOCK-RELOAD] " + reloadBlock);
  }

  /** 验证 1 行接线 API（validateAndRecordWrap / shouldAdvanceLastClient / WARP 二次回绕）。 */
  private static void testOneLineWiringHooksBlockDoubleWrapAndHighReload() {
    L058_ClockWrapMonotonicGuard hook = new L058_ClockWrapMonotonicGuard();
    long highStart = U32_WRAP_MOD - 1000L;

    check(hook.validateAndRecordWrap(highStart, 1000L, true).allowedEvent(), "首次合法回绕钩子放行");
    check(hook.shouldAdvanceLastClient(highStart, 1000L), "首次合法回绕允许推进 lastClient");
    check(hook.windowWrapCount() == 1 && hook.isWindowWrapped(), "首次回绕后计数应为 1");

    Signal highReload = hook.validateAndRecordWrap(51_000L, U32_WRAP_MOD - 500L, false);
    check(
        highReload.kind() == Signal.Kind.CLOCK && highReload.hard() && highReload.weight() == 100,
        "钩子必须硬拦截高位重装");
    check(!hook.shouldAdvanceLastClient(51_000L, U32_WRAP_MOD - 500L), "钩子禁止高位重装更新 lastClient");

    Signal secondWrap = hook.validateAndRecordWrap(U32_WRAP_MOD - 500L, 500L, true);
    check(
        secondWrap.kind() == Signal.Kind.CLOCK
            && secondWrap.hard()
            && secondWrap.weight() == 100,
        "钩子必须硬拦截同窗口二次 U32 回绕，实际=" + secondWrap);
    check(hook.windowWrapCount() == 1, "二次回绕拒绝后不应破坏窗口状态");

    // 跨 WARP/BLINK 偷渡高位重装同样拦截
    L058_ClockWrapMonotonicGuard warpGuard = new L058_ClockWrapMonotonicGuard();
    check(warpGuard.observe(0L, highStart, Transition.STAGE_ENTRY).allowedEvent(), "WARP 初始放行");
    check(warpGuard.observe(1000L, 500L, Transition.NONE).allowedEvent(), "WARP 前首次回绕放行");
    Signal warpReload = warpGuard.observe(2000L, U32_WRAP_MOD - 400L, Transition.WARP);
    check(
        warpReload.kind() == Signal.Kind.CLOCK && warpReload.hard() && warpReload.weight() == 100,
        "WARP 过渡期间高位重装必须触发 CLOCK 硬拦截，实际=" + warpReload);
    check(warpGuard.lastClient() == 500L, "WARP 高位重装不得修改 lastClient");
  }

  /**
   * 用例 (b)：合法单次 U32 跨零回绕（真实 49.7 天连续运行，1.0x 速率推进），
   * 以及跨零瞬间 <= 150ms 高位延迟旧包乱序，断言 Signal.OK 零误报且 lastClient 不回退到高位区。
   */
  private static void testLegitimateSingleU32WrapAndPreWrapReorder() {
    L058_ClockWrapMonotonicGuard guard = new L058_ClockWrapMonotonicGuard();
    MovementConsistencyValidator baseline = newBaselineValidator();

    long startClient = U32_WRAP_MOD - 2500L;
    check(guard.observe(0L, startClient, Transition.STAGE_ENTRY).allowedEvent(), "合法初始放行");
    check(
        observeBaseline(baseline, 0L, startClient, Transition.STAGE_ENTRY).allowedEvent(),
        "基线合法初始放行");

    // 连续运行 24 秒（4 个完整 6s 窗口），第 1 个窗口在 t=2500ms 正常跨零
    for (int t = 250; t <= 24_000; t += 250) {
      long client = (startClient + t) % U32_WRAP_MOD;
      Signal guardSig = guard.observe(t, client, Transition.NONE);
      Signal baseSig = observeBaseline(baseline, t, client, Transition.NONE);
      check(guardSig.allowedEvent(), "合法 1.0x 跨零在 t=" + t + " 必须返回 Signal.OK，实际=" + guardSig);
      check(baseSig.allowedEvent(), "基线在 t=" + t + " 亦应放行");
    }

    // 专项边界：跨零瞬间紧随 1 个 <= 150ms 高位延迟旧包
    L058_ClockWrapMonotonicGuard reorderGuard = new L058_ClockWrapMonotonicGuard();
    check(
        reorderGuard.observe(0L, U32_WRAP_MOD - 500L, Transition.STAGE_ENTRY).allowedEvent(),
        "跨零乱序测试初始放行");
    check(reorderGuard.observe(550L, 50L, Transition.NONE).allowedEvent(), "正常跨零至 50ms 放行");
    Signal delayedOldPacket =
        reorderGuard.observe(570L, U32_WRAP_MOD - 20L, Transition.NONE); // 70ms 延迟旧包
    check(delayedOldPacket.allowedEvent(), "跨零 70ms 高位延迟旧包应按乱序放行，实际=" + delayedOldPacket);
    check(reorderGuard.lastClient() == 50L, "高位延迟旧包绝不得将 lastClient 推回高位区");
    check(reorderGuard.windowMaxClient() == 50L, "高位延迟旧包不得污染 windowMaxClient");
    check(reorderGuard.reorderCount() == 1, "高位延迟旧包应计入 reorderCount");

    // 继续正常推进至窗口结算，不误报
    check(reorderGuard.observe(6000L, 5500L, Transition.NONE).allowedEvent(), "乱序后窗口正常结算");
    check(!reorderGuard.isWindowWrapped() && reorderGuard.windowWrapCount() == 0, "窗口滚动后回绕状态清零");
  }

  /**
   * 用例 (c)：窗口内高频乱序抖动（<= 150ms）与正常 STAGE_ENTRY 切图重置，
   * 断言行为与基线 MovementConsistencyValidator 一致。
   */
  private static void testInWindowReorderJitterAndStageEntryReset() {
    L058_ClockWrapMonotonicGuard guard = new L058_ClockWrapMonotonicGuard();
    MovementConsistencyValidator baseline = newBaselineValidator();

    check(guard.observe(0L, 10_000L, Transition.STAGE_ENTRY).allowedEvent(), "抖动测试胶囊初始放行");
    check(
        observeBaseline(baseline, 0L, 10_000L, Transition.STAGE_ENTRY).allowedEvent(),
        "抖动测试基线初始放行");

    // 10s 内 3 次 <= 150ms 乱序抖动均应放行，第 4 次均应触发 CLOCK 软拦截（与基线完全一致）
    long[][] jitterSteps = {
      {1000L, 11_000L},
      {1050L, 10_900L}, // reorder #1 (-100ms)
      {2000L, 12_000L},
      {2050L, 11_860L}, // reorder #2 (-140ms)
      {3000L, 13_000L},
      {3050L, 12_920L}, // reorder #3 (-80ms)
      {4000L, 14_000L},
      {4050L, 13_900L}, // reorder #4 -> 超过 10s 窗口 3 次上限
    };
    for (int i = 0; i < jitterSteps.length; i++) {
      long at = jitterSteps[i][0];
      long client = jitterSteps[i][1];
      Signal gSig = guard.observe(at, client, Transition.NONE);
      Signal bSig = observeBaseline(baseline, at, client, Transition.NONE);
      check(
          gSig.allowedEvent() == bSig.allowedEvent() && gSig.kind() == bSig.kind(),
          "乱序步 #" + i + " 胶囊与基线行为必须一致: guard=" + gSig + " base=" + bSig);
    }

    // STAGE_ENTRY 切图重置：前图发生合法回绕后，切图必须清零 windowWrapped 与 windowWrapCount
    L058_ClockWrapMonotonicGuard stageGuard = new L058_ClockWrapMonotonicGuard();
    check(
        stageGuard.observe(0L, U32_WRAP_MOD - 800L, Transition.STAGE_ENTRY).allowedEvent(),
        "图 A 初始放行");
    check(stageGuard.observe(1000L, 200L, Transition.NONE).allowedEvent(), "图 A 合法回绕放行");
    check(stageGuard.isWindowWrapped() && stageGuard.windowWrapCount() == 1, "图 A 已标记回绕");

    check(
        stageGuard.observe(2000L, U32_WRAP_MOD - 600L, Transition.STAGE_ENTRY).allowedEvent(),
        "切入图 B STAGE_ENTRY 放行");
    check(
        !stageGuard.isWindowWrapped() && stageGuard.windowWrapCount() == 0,
        "STAGE_ENTRY 必须清零 windowWrapped 与 windowWrapCount");
    check(stageGuard.observe(3000L, 400L, Transition.NONE).allowedEvent(), "图 B 再次合法回绕不得被前图污染");
    check(stageGuard.observe(8000L, 5400L, Transition.NONE).allowedEvent(), "图 B 6s 窗口正常结算");
  }

  /** 用例 (d)：连续多窗口边界压力 Fuzz（合法流 0% 误报，注入高位重装/二次回绕 100% 拦截）。 */
  private static void testMultiWindowBoundaryStressFuzz() {
    Random rng = new Random(20260580L);
    fuzzLegitimateMultiWindowTraffic(rng);
    fuzzMaliciousHighReloadAndDoubleWrap(rng);
  }

  private static void fuzzLegitimateMultiWindowTraffic(Random rng) {
    for (int round = 0; round < 40; round++) {
      L058_ClockWrapMonotonicGuard guard = new L058_ClockWrapMonotonicGuard();
      long serverAt = 0L;
      long clientRaw = (round % 2 == 0) ? (U32_WRAP_MOD - 1500L - rng.nextInt(1500)) : 50_000L;
      check(guard.observe(serverAt, clientRaw, Transition.STAGE_ENTRY).allowedEvent(), "Fuzz 合法初始");

      long lastJitterAt = -20_000L;
      for (int step = 0; step < 120; step++) {
        long dt = 250L + rng.nextInt(100);
        serverAt += dt;
        if (step == 60 && round % 3 == 0) {
          clientRaw = U32_WRAP_MOD - 1000L - rng.nextInt(500);
          check(
              guard.observe(serverAt, clientRaw, Transition.STAGE_ENTRY).allowedEvent(),
              "Fuzz 合法切图 round=" + round);
          continue;
        }
        clientRaw = (clientRaw + dt) % U32_WRAP_MOD;
        Signal sig = guard.observe(serverAt, clientRaw, Transition.NONE);
        check(
            sig.allowedEvent(),
            "Fuzz 合法推进不应误报 round=" + round + " step=" + step + " sig=" + sig);

        if (serverAt - lastJitterAt > 11_000L && rng.nextInt(8) == 0) {
          long jitterBack = 20L + rng.nextInt(110);
          long jitterClient = (clientRaw - jitterBack + U32_WRAP_MOD) % U32_WRAP_MOD;
          serverAt += 20L;
          lastJitterAt = serverAt;
          Signal jitterSig = guard.observe(serverAt, jitterClient, Transition.NONE);
          check(
              jitterSig.allowedEvent(),
              "Fuzz 合法 <=150ms 抖动不应误报 round=" + round + " step=" + step + " sig=" + jitterSig);
        }
      }
    }
  }

  private static void fuzzMaliciousHighReloadAndDoubleWrap(Random rng) {
    int blocked = 0;
    for (int round = 0; round < 100; round++) {
      L058_ClockWrapMonotonicGuard guard = new L058_ClockWrapMonotonicGuard();
      long startClient = U32_WRAP_MOD - 500L - rng.nextInt(2000);
      check(guard.observe(0L, startClient, Transition.STAGE_ENTRY).allowedEvent(), "攻击轮初始");
      check(
          guard.observe(500L, 500L + rng.nextInt(500), Transition.NONE).allowedEvent(),
          "攻击轮首次回绕");

      long boostedClient = 20_000L + rng.nextInt(35_000);
      check(guard.observe(3000L, boostedClient, Transition.NONE).allowedEvent(), "攻击轮窗口内加速");

      long highReloadClient = HIGH_BAND_START + rng.nextInt((int) U32_WRAP_MARGIN_MS - 100);
      Signal attackSig = guard.observe(5500L, highReloadClient, Transition.NONE);
      check(
          attackSig.kind() == Signal.Kind.CLOCK
              && attackSig.hard()
              && attackSig.weight() == 100,
          "攻击轮 #" + round + " 高位重装必须硬拦截，实际=" + attackSig);
      check(guard.lastClient() == boostedClient, "攻击轮 #" + round + " lastClient 不得被污染");
      blocked++;
    }
    check(blocked == 100, "100 轮恶意高位重装应 100% 硬拦截");
  }
}
