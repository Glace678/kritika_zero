// 【模块职责】对 L058_GaugeSingleChargeGuard 进行确定性回归验证，覆盖单段、多段、EX/非EX混合包及异常清理。
// 【上游入口与下游输出】提供独立 main 入口直接调用 L058_GaugeSingleChargeGuard、SkillCast 与 Phase8GameplayRouter，断言失败时抛出异常。
// 【线程模型与不变量】单线程确定性执行，所有用例在 finally 中清理 Phase8GameplayRouter 觉醒状态并校验 ThreadLocal 栈深归零。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增守卫边界语义时同步补充对应场景断言，并通过 javac + java -ea 独立运行确认通过。

package org.jfzr.redteam.fuzz;

import org.jfzr.combat.SkillCast;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.redteam.guards.L058_GaugeSingleChargeGuard;

/**
 * L058 批次幂等单点充能守卫确定性回归测试套件。
 */
public final class L058_GaugeSingleChargeTest {
  private static final int CHAR_SINGLE = 58001;
  private static final int CHAR_MULTI = 58002;
  private static final int CHAR_MIXED = 58003;
  private static final int CHAR_EXC = 58004;
  private static final int CHAR_OTHER = 58005;

  private static int passedAssertions;

  private L058_GaugeSingleChargeTest() {}

  public static void main(String[] args) {
    verifySingleNonExHit();
    verifyMultiHitAndFallbackDelta();
    verifyMixedExAndNonExPacket();
    verifyExceptionCleanupAndEdgeCases();
    assertEquals(0, L058_GaugeSingleChargeGuard.activeDepth(), "final thread-local depth");
    System.out.println(
        "ALL L058_GaugeSingleChargeTest CHECKS PASSED (" + passedAssertions + " assertions)");
  }

  /**
   * 场景 1：单次非 EX 命中。先对比未接线基线复现双倍充能（+20.0 / +20L），
   * 再验证接入守卫后内层已记 1 次 -> 外层差额 0，严格单次充能 +10.0 EX 与 +10L 觉醒。
   */
  private static void verifySingleNonExHit() {
    SkillCast baselineCasts = new SkillCast();
    Phase8GameplayRouter.clearAwakeningState(CHAR_SINGLE);
    try {
      // 未接线基线：内层记 1 次 + 外层再记 1 次 -> 双倍充能
      baselineCasts.recordAuthoritativeHits(CHAR_SINGLE, 1);
      Phase8GameplayRouter.chargeServerAwakeningGauge(CHAR_SINGLE, 10L);
      baselineCasts.recordAuthoritativeHits(CHAR_SINGLE, 1);
      Phase8GameplayRouter.chargeServerAwakeningGauge(CHAR_SINGLE, 10L);
      assertDoubleEquals(20.0, baselineCasts.exGauge(CHAR_SINGLE), "baseline double EX charge");
      assertEquals(
          20L,
          Phase8GameplayRouter.serverAwakeningGauge(CHAR_SINGLE),
          "baseline double awakening charge");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(CHAR_SINGLE);
    }

    SkillCast guardedCasts = new SkillCast();
    try {
      try (var scope = L058_GaugeSingleChargeGuard.openBatch(CHAR_SINGLE)) {
        // 内层 StageProjectileContact.finishProjectileContact 完成 1 次非 EX 充能
        guardedCasts.recordAuthoritativeHits(CHAR_SINGLE, 1);
        Phase8GameplayRouter.chargeServerAwakeningGauge(CHAR_SINGLE, 10L);
        L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_SINGLE, 1);

        // 外层 CombatHandler.onHitReport 拦截到 1 个 0xE776 帧并计算差额
        int delta = L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_SINGLE, 1);
        assertEquals(0, delta, "single non-EX outer remaining delta");
        applyOuterCharge(guardedCasts, CHAR_SINGLE, delta);
      }
      assertDoubleEquals(10.0, guardedCasts.exGauge(CHAR_SINGLE), "guarded single EX charge");
      assertEquals(
          10L,
          Phase8GameplayRouter.serverAwakeningGauge(CHAR_SINGLE),
          "guarded single awakening charge");
      assertEquals(0, L058_GaugeSingleChargeGuard.activeDepth(), "depth after single hit");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(CHAR_SINGLE);
    }
  }

  /**
   * 场景 2：单包多段非 EX 命中（N 次命中精确充能 N 次）及未走内层记账路径的差额兜底补记。
   */
  private static void verifyMultiHitAndFallbackDelta() {
    SkillCast casts = new SkillCast();
    Phase8GameplayRouter.clearAwakeningState(CHAR_MULTI);
    try {
      int n = 5;
      try (var scope = L058_GaugeSingleChargeGuard.openBatch(CHAR_MULTI)) {
        for (int i = 0; i < n; i++) {
          casts.recordAuthoritativeHits(CHAR_MULTI, 1);
          Phase8GameplayRouter.chargeServerAwakeningGauge(CHAR_MULTI, 10L);
          L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_MULTI, 1);
        }
        int delta = L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_MULTI, n);
        assertEquals(0, delta, "multi-hit outer delta when all inner charged");
        applyOuterCharge(casts, CHAR_MULTI, delta);
      }
      assertDoubleEquals(50.0, casts.exGauge(CHAR_MULTI), "multi-hit EX total");
      assertEquals(
          50L, Phase8GameplayRouter.serverAwakeningGauge(CHAR_MULTI), "multi-hit awakening total");

      // 部分命中走内层（2 次），部分命中未走内层（观测共 5 次）-> 外层精确补记差额 3 次
      try (var scope = L058_GaugeSingleChargeGuard.openBatch(CHAR_MULTI)) {
        for (int i = 0; i < 2; i++) {
          casts.recordAuthoritativeHits(CHAR_MULTI, 1);
          Phase8GameplayRouter.chargeServerAwakeningGauge(CHAR_MULTI, 10L);
          L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_MULTI, 1);
        }
        int delta = L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_MULTI, 5);
        assertEquals(3, delta, "partial inner fallback outer delta");
        applyOuterCharge(casts, CHAR_MULTI, delta);
      }
      assertDoubleEquals(100.0, casts.exGauge(CHAR_MULTI), "after fallback delta EX total");
      assertEquals(
          100L,
          Phase8GameplayRouter.serverAwakeningGauge(CHAR_MULTI),
          "after fallback delta awakening total");
      assertEquals(0, L058_GaugeSingleChargeGuard.activeDepth(), "depth after multi-hit");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(CHAR_MULTI);
    }
  }

  /**
   * 场景 3：EX 命中与非 EX 命中混合包（EX 不充能，非 EX 精确 1x 充能）。
   */
  private static void verifyMixedExAndNonExPacket() {
    SkillCast casts = new SkillCast();
    Phase8GameplayRouter.clearAwakeningState(CHAR_MIXED);
    try {
      int exHits = 2;
      int nonExHits = 3;
      int settledPlayerHits = exHits + nonExHits;
      try (var scope = L058_GaugeSingleChargeGuard.openBatch(CHAR_MIXED)) {
        // 模拟内层处理：EX 命中不充能、不登记；非 EX 命中各充能 1 次并登记
        for (int i = 0; i < nonExHits; i++) {
          casts.recordAuthoritativeHits(CHAR_MIXED, 1);
          Phase8GameplayRouter.chargeServerAwakeningGauge(CHAR_MIXED, 10L);
          L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_MIXED, 1);
        }
        int observedNonEx = Math.max(0, settledPlayerHits - exHits);
        int delta = L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_MIXED, observedNonEx);
        assertEquals(0, delta, "mixed packet outer delta");
        applyOuterCharge(casts, CHAR_MIXED, delta);
      }
      assertDoubleEquals(30.0, casts.exGauge(CHAR_MIXED), "mixed packet EX gauge");
      assertEquals(
          30L,
          Phase8GameplayRouter.serverAwakeningGauge(CHAR_MIXED),
          "mixed packet awakening gauge");
      assertEquals(0, L058_GaugeSingleChargeGuard.activeDepth(), "depth after mixed packet");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(CHAR_MIXED);
    }
  }

  /**
   * 场景 4：异常抛出时 try-with-resources 正确清理线程局部状态，不污染后续会话，并覆盖嵌套与边界条件。
   */
  private static void verifyExceptionCleanupAndEdgeCases() {
    boolean caught = false;
    try (var scope = L058_GaugeSingleChargeGuard.openBatch(CHAR_EXC)) {
      L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_EXC, 2);
      assertEquals(1, L058_GaugeSingleChargeGuard.activeDepth(), "depth inside throwing batch");
      throw new ArithmeticException("simulated combat overflow");
    } catch (ArithmeticException expected) {
      caught = true;
    }
    assertTrue(caught, "ArithmeticException must propagate");
    assertEquals(0, L058_GaugeSingleChargeGuard.activeDepth(), "depth cleared after exception");

    // 后续同线程会话（同角色与不同角色）不应受之前异常批次遗留计数污染
    try (var nextSame = L058_GaugeSingleChargeGuard.openBatch(CHAR_EXC)) {
      assertEquals(
          1,
          L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_EXC, 1),
          "clean subsequent batch for same character");
    }
    try (var nextOther = L058_GaugeSingleChargeGuard.openBatch(CHAR_OTHER)) {
      assertEquals(
          2,
          L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_OTHER, 2),
          "clean subsequent batch for other character");
    }

    // 嵌套批次、幂等关闭与边界短路
    verifyNestedAndBoundaryCases();
  }

  private static void verifyNestedAndBoundaryCases() {
    // 嵌套批次隔离：外层 CHAR_EXC，内层 CHAR_OTHER 与同角色 CHAR_EXC
    try (var outer = L058_GaugeSingleChargeGuard.openBatch(CHAR_EXC)) {
      L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_EXC, 1);
      try (var innerOther = L058_GaugeSingleChargeGuard.openBatch(CHAR_OTHER)) {
        L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_OTHER, 3);
        assertEquals(2, L058_GaugeSingleChargeGuard.activeDepth(), "nested depth");
        assertEquals(
            0,
            L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_OTHER, 3),
            "nested other char deducted");
        innerOther.close(); // 幂等重复关闭
      }
      assertEquals(1, L058_GaugeSingleChargeGuard.activeDepth(), "outer depth after inner close");
      assertEquals(
          1,
          L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_EXC, 2),
          "outer char retains its own inner count");
    }
    assertEquals(0, L058_GaugeSingleChargeGuard.activeDepth(), "depth after nested exit");

    // 无 openBatch 时 recordInnerCharge 静默无副作用，remainingOuterHits 保留兜底返回
    L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_EXC, 5);
    assertEquals(0, L058_GaugeSingleChargeGuard.activeDepth(), "no stack created without openBatch");
    assertEquals(
        3,
        L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_EXC, 3),
        "fallback outside openBatch");

    // characterId <= 0 或 observedNonExHits <= 0 零开销短路
    try (var noop = L058_GaugeSingleChargeGuard.openBatch(0L)) {
      assertEquals(0, L058_GaugeSingleChargeGuard.activeDepth(), "zero charId noop");
      L058_GaugeSingleChargeGuard.recordInnerCharge(0L, 1);
      L058_GaugeSingleChargeGuard.recordInnerCharge(-1L, 1);
      assertEquals(0, L058_GaugeSingleChargeGuard.remainingOuterHits(0L, 5), "zero charId -> 0");
      assertEquals(0, L058_GaugeSingleChargeGuard.remainingOuterHits(-9L, 5), "neg charId -> 0");
      assertEquals(
          0, L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_EXC, 0), "zero hits -> 0");
      assertEquals(
          0, L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_EXC, -3), "neg hits -> 0");
    }

    // 饱和加法防溢出
    try (var sat = L058_GaugeSingleChargeGuard.openBatch(CHAR_EXC)) {
      L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_EXC, Integer.MAX_VALUE);
      L058_GaugeSingleChargeGuard.recordInnerCharge(CHAR_EXC, 100);
      assertEquals(
          0,
          L058_GaugeSingleChargeGuard.remainingOuterHits(CHAR_EXC, 100),
          "saturated inner charge never overflows negative");
    }
  }

  private static void applyOuterCharge(SkillCast casts, int characterId, int delta) {
    if (delta <= 0) {
      return;
    }
    casts.recordAuthoritativeHits(characterId, delta);
    Phase8GameplayRouter.chargeServerAwakeningGauge(characterId, delta * 10L);
  }

  private static void assertTrue(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
    passedAssertions++;
  }

  private static void assertEquals(long expected, long actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected=" + expected + ", actual=" + actual);
    }
    passedAssertions++;
  }

  private static void assertDoubleEquals(double expected, double actual, String label) {
    if (Math.abs(expected - actual) > 1e-6) {
      throw new AssertionError(label + ": expected=" + expected + ", actual=" + actual);
    }
    passedAssertions++;
  }
}
