// 【职责】L064 红队契约单测：验证 L064_EnhanceSdbRateContractGuard 对符文加成与强化基础概率的边界、异常与跨页签一致换算。
// 【上下游】直接驱动 org.jfzr.redteam.guards.L064_EnhanceSdbRateContractGuard，零数据库与网络依赖。
// 【线程模型与不变量】纯内存单线程断言；任意断言失败立即抛 AssertionError 并以非零退出码终止。
// 【安全修改指南】变更 L064_EnhanceSdbRateContractGuard 后必须重跑本测试确保所有边界用例 100% 通过。
package org.jfzr.redteam.fuzz;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.redteam.guards.L064_EnhanceSdbRateContractGuard;

public final class L064_EnhanceSdbRateContractTest {
  public static void main(String[] args) {
    verifyRuneBonusRejectsNonFiniteAndNonPositive();
    verifyRuneBonusCrossTabParityAndUnits();
    verifyEnhanceBaseChanceBoundariesAndOverflow();
    verifyEnhanceBaseChanceRejectsInvalidValues();
    System.out.println("ALL L064 ENHANCE SDB RATE CONTRACT TESTS PASSED");
  }

  private static void verifyRuneBonusRejectsNonFiniteAndNonPositive() {
    double[] invalidVals = {
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY,
      Double.NaN,
      -10.0,
      -0.01,
      0.0,
      -0.0
    };
    for (double val : invalidVals) {
      checkEquals(
          0,
          L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("SuccessRate", val),
          "parseRuneBonusBps(SuccessRate, " + val + ") 必须 fail-closed 返回 0");
      checkEquals(
          0,
          L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("BonusBps", val),
          "parseRuneBonusBps(BonusBps, " + val + ") 必须 fail-closed 返回 0");
    }

    String[] invalidStrings = {"Infinity", "-Infinity", "NaN", "-10.0", "0.0", "", "not_a_number"};
    for (String raw : invalidStrings) {
      checkEquals(
          0,
          L064_EnhanceSdbRateContractGuard.parseRuneBonusBps(Map.of("AddSuccessRate", raw)),
          "parseRuneBonusBps(Map AddSuccessRate=" + raw + ") 必须 fail-closed 返回 0");
    }
    checkEquals(
        0,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps(null),
        "parseRuneBonusBps(null) 必须返回 0");
    checkEquals(
        0,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps(Map.of()),
        "parseRuneBonusBps(empty) 必须返回 0");
    System.out.println("PASS [1/4]: parseRuneBonusBps rejects Infinity/-Infinity/NaN/negative/malformed");
  }

  private static void verifyRuneBonusCrossTabParityAndUnits() {
    // CONSUME_TAB (SuccessRate) 与 MATERIAL_TAB (AddSuccessRate) 对 0.15 一致换算为 1500 bps
    checkEquals(
        1500,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("AddSuccessRate", 0.15),
        "AddSuccessRate=0.15 应换算为 1500 bps");
    checkEquals(
        1500,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("SuccessRate", 0.15),
        "SuccessRate=0.15 应换算为 1500 bps");
    checkEquals(
        1500,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps(Map.of("AddSuccessRate", "0.15")),
        "Map(AddSuccessRate=0.15) 应换算为 1500 bps");
    checkEquals(
        1500,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps(Map.of("SuccessRate", "0.15")),
        "Map(SuccessRate=0.15) 应换算为 1500 bps");

    // bps 后缀键按基点直接换算并封顶 10000
    checkEquals(
        750,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("BonusBps", 750.0),
        "BonusBps=750 应返回 750 bps");
    checkEquals(
        750,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps(Map.of("BonusBps", "750")),
        "Map(BonusBps=750) 应返回 750 bps");
    checkEquals(
        10000,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("SuccessRateBps", 25000.0),
        "SuccessRateBps=25000 应封顶为 10000 bps");

    // 百分比区间 (1.0, 100.0]、超大值 > 100.0 与 val == 1.0 显式常量口径
    checkEquals(
        5000,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("SuccessRate", 0.5),
        "SuccessRate=0.5 应换算为 5000 bps");
    checkEquals(
        L064_EnhanceSdbRateContractGuard.UNIT_ONE_RUNE_BONUS_BPS,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("SuccessRate", 1.0),
        "SuccessRate=1.0 应与 UNIT_ONE_RUNE_BONUS_BPS 保持一致");
    checkEquals(
        1500,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("SuccessRate", 15.0),
        "SuccessRate=15.0 应按百分比换算为 1500 bps");
    checkEquals(
        10000,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("SuccessRate", 100.0),
        "SuccessRate=100.0 应封顶为 10000 bps");
    checkEquals(
        10000,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("SuccessRate", 150.0),
        "SuccessRate=150.0 应封顶为 10000 bps");
    checkEquals(
        10000,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps("SuccessRate", 1e15),
        "SuccessRate=1e15 应封顶为 10000 bps");

    // 多键优先级：空白高优键跳过，回落到后续有效键
    Map<String, String> multi = new LinkedHashMap<>();
    multi.put("BonusBps", "   ");
    multi.put("SuccessRate", "0.15");
    checkEquals(
        1500,
        L064_EnhanceSdbRateContractGuard.parseRuneBonusBps(multi),
        "空白 BonusBps 应跳过并解析 SuccessRate=0.15 为 1500 bps");
    System.out.println("PASS [2/4]: parseRuneBonusBps cross-tab parity (0.15->1500 bps, BonusBps=750)");
  }

  private static void verifyEnhanceBaseChanceBoundariesAndOverflow() {
    checkEquals(
        0,
        L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps("SuccessRate", 0.0, 3),
        "显式 0.0 必须精确返回 0 bps");
    checkEquals(
        0,
        L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps("SuccessRate", -0.0, 3),
        "-0.0 必须精确返回 0 bps");
    checkEquals(
        1,
        L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps("SuccessRate", 1e-6, 6),
        "极小正小数 1e-6 必须保底返回 1 bps");
    checkEquals(
        5000,
        L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps("SuccessRate", 0.5, 7),
        "0.5 必须换算为 5000 bps");
    checkEquals(
        10000,
        L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps("SuccessRate", 1.0, 8),
        "1.0 必须换算为 10000 bps");
    checkEquals(
        10000,
        L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps("SuccessRate", 2147483648.0, 3),
        "2147483648.0 必须防溢出封顶为 10000 bps");
    checkEquals(
        10000,
        L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps("SuccessRate", 1e15, 4),
        "1e15 必须防溢出封顶为 10000 bps");
    checkEquals(
        10000,
        L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps("SuccessRate", 4294967796.0, 5),
        "4294967796.0 必须防溢出封顶为 10000 bps");
    checkEquals(
        10000,
        L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps(
            "SuccessProbability", Double.MAX_VALUE, 9),
        "Double.MAX_VALUE 必须防溢出封顶为 10000 bps");
    System.out.println("PASS [3/4]: parseEnhanceBaseChanceBps handles 0.0, 1e-6, 0.5, 1.0 and overflow caps");
  }

  private static void verifyEnhanceBaseChanceRejectsInvalidValues() {
    double[] invalidVals = {
      -5.0,
      -500.0,
      Double.NaN,
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY
    };
    for (double raw : invalidVals) {
      expectIllegalArgument(
          () -> L064_EnhanceSdbRateContractGuard.parseEnhanceBaseChanceBps("SuccessRate", raw, 4),
          "基础强化概率非法值 " + raw + " 必须抛出 IllegalArgumentException");
    }
    System.out.println("PASS [4/4]: parseEnhanceBaseChanceBps throws IllegalArgumentException on -5.0/NaN/±Infinity");
  }

  private static void checkEquals(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }
}
