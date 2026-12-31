/* 【模块职责】验证 CrossLevelBalanceEngine 的乘积防溢出钳制、safeRatio 区间校验与稀疏曲线最近邻查找。
 * 【上游入口与下游输出】独立 main 入口执行边界矩阵断言，退出码 0 表示全部边界用例通过。
 * 【线程模型与不变量】纯内存无外部资源依赖，不写入任何数据库或文件系统。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 CrossLevelBalanceEngine 边界或上限常量后须同步复跑本测试。
 */

package org.jfzr.zenith;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.feature.zenith.CrossLevelBalanceEngine;
import org.jfzr.feature.zenith.CrossLevelBalanceEngine.LevelCurve;
import org.jfzr.feature.zenith.CrossLevelBalanceEngine.ScaledCombatStats;

public final class L035CrossLevelOverflowTest {
  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrowsIae(Runnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
  }

  private static LevelCurve curve(int level, double powerScale, double speedScale) {
    return new LevelCurve(
        level,
        100.0 * powerScale,
        50.0 * powerScale,
        1000.0 * powerScale,
        500.0 * powerScale,
        20.0 * powerScale,
        1.0,
        1.0,
        0.0,
        0.0,
        1.0,
        1.0,
        speedScale,
        speedScale);
  }

  public static void main(String[] args) {
    testOverflowProductClamping();
    testInvalidBaseStatsSanitization();
    testSafeRatioBoundsValidation();
    testSparseCurveNearestNeighbor();
    testFullLevelRangeMonotonicity();
    System.out.println("ALL L035 CROSS-LEVEL OVERFLOW & BOUNDARY TESTS PASSED (5/5)!");
  }

  private static void testOverflowProductClamping() {
    Map<Integer, LevelCurve> map = new LinkedHashMap<>();
    map.put(15, curve(15, 1.0, 1.0));
    map.put(75, curve(75, 100.0, 10.0));
    var engine = CrossLevelBalanceEngine.fromCurves(map);

    ScaledCombatStats stats =
        engine.scaleMember(
            1001L, 15, 75, 1e308, Double.MAX_VALUE, 1e308, 1e308, 1e308, 1e308, Double.MAX_VALUE);

    double statCap = CrossLevelBalanceEngine.MAX_SCALED_COMBAT_STAT;
    double speedCap = CrossLevelBalanceEngine.MAX_SCALED_SPEED;
    check(Double.isFinite(stats.attackPower()) && stats.attackPower() == statCap,
        "1e308 攻击经 35x 缩放须钳制到 MAX_SCALED_COMBAT_STAT，实际=" + stats.attackPower());
    check(Double.isFinite(stats.armor()) && stats.armor() == statCap,
        "Double.MAX_VALUE 护甲须钳制到 MAX_SCALED_COMBAT_STAT");
    check(Double.isFinite(stats.maxHp()) && stats.maxHp() == statCap,
        "1e308 生命须钳制到 MAX_SCALED_COMBAT_STAT");
    check(Double.isFinite(stats.maxMp()) && stats.maxMp() == statCap,
        "1e308 魔力须钳制到 MAX_SCALED_COMBAT_STAT");
    check(Double.isFinite(stats.criticalRating()) && stats.criticalRating() == statCap,
        "1e308 暴击须钳制到 MAX_SCALED_COMBAT_STAT");
    check(Double.isFinite(stats.attackSpeed()) && stats.attackSpeed() == speedCap,
        "1e308 攻速须钳制到 MAX_SCALED_SPEED");
    check(Double.isFinite(stats.moveSpeed()) && stats.moveSpeed() == speedCap,
        "Double.MAX_VALUE 移速须钳制到 MAX_SCALED_SPEED");
    check(stats.dropProtected(), "Lv15->Lv75 跨级须开启掉落保护");
  }

  private static void testInvalidBaseStatsSanitization() {
    Map<Integer, LevelCurve> map = new LinkedHashMap<>();
    map.put(15, curve(15, 1.0, 1.0));
    map.put(75, curve(75, 50.0, 2.0));
    var engine = CrossLevelBalanceEngine.fromCurves(map);

    ScaledCombatStats stats =
        engine.scaleMember(
            1002L,
            15,
            75,
            -500.0,
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            -0.0,
            Double.NaN,
            Double.POSITIVE_INFINITY);

    check(stats.attackPower() == 0.0, "负攻击基础属性须归零");
    check(stats.armor() == 0.0, "NaN 护甲基础属性须归零");
    check(stats.maxHp() == 0.0, "+Infinity 生命基础属性须归零");
    check(stats.maxMp() == 0.0, "-Infinity 魔力基础属性须归零");
    check(Double.doubleToRawLongBits(stats.criticalRating()) == 0L, "-0.0 基础属性须规范化为 +0.0");
    check(stats.attackSpeed() == 0.0, "NaN 攻速基础属性须归零");
    check(stats.moveSpeed() == 0.0, "+Infinity 移速基础属性须归零");
  }

  private static void testSafeRatioBoundsValidation() {
    checkThrowsIae(
        () -> CrossLevelBalanceEngine.safeRatio(100.0, 10.0, 5.0, 1.0),
        "倒置区间 (5.0, 1.0) 必须抛出 IllegalArgumentException");
    checkThrowsIae(
        () -> CrossLevelBalanceEngine.safeRatio(100.0, 10.0, -5.0, 2.0),
        "负下界 (-5.0, 2.0) 必须抛出 IllegalArgumentException");
    checkThrowsIae(
        () -> CrossLevelBalanceEngine.safeRatio(100.0, 10.0, 0.0, 2.0),
        "零下界 (0.0, 2.0) 必须抛出 IllegalArgumentException");
    checkThrowsIae(
        () -> CrossLevelBalanceEngine.safeRatio(100.0, 10.0, Double.NaN, 2.0),
        "NaN 下界必须抛出 IllegalArgumentException");
    checkThrowsIae(
        () -> CrossLevelBalanceEngine.safeRatio(100.0, 10.0, 0.5, Double.POSITIVE_INFINITY),
        "+Infinity 上界必须抛出 IllegalArgumentException");
    checkThrowsIae(
        () -> CrossLevelBalanceEngine.safeRatio(100.0, 10.0, Double.NEGATIVE_INFINITY, 2.0),
        "-Infinity 下界必须抛出 IllegalArgumentException");

    check(CrossLevelBalanceEngine.safeRatio(100.0, 10.0, 1.0, 1.0) == 1.0,
        "单点合法区间 (1.0, 1.0) 应返回 1.0");
    check(CrossLevelBalanceEngine.safeRatio(100.0, 0.0, 0.2, 5.0) == 1.0,
        "除零回退应返回钳制后的 1.0");
    check(CrossLevelBalanceEngine.safeRatio(100.0, 0.0, 2.0, 5.0) == 2.0,
        "minRatio > 1.0 时除零回退应钳制到 minRatio");
  }

  private static void testSparseCurveNearestNeighbor() {
    // 刻意逆序插入 {75, 15}，验证内部按等级升序且等距取低等级侧
    Map<Integer, LevelCurve> sparse = new LinkedHashMap<>();
    sparse.put(75, curve(75, 40.0, 2.0));
    sparse.put(15, curve(15, 1.0, 1.0));
    var engine = CrossLevelBalanceEngine.fromCurves(sparse);

    check(engine.curveFor(45).level() == 15,
        "稀疏曲线 {75, 15} 查询等距 Lv45 须匹配低等级侧 Lv15，实际=" + engine.curveFor(45).level());
    check(engine.curveFor(44).level() == 15, "查询 Lv44 须匹配更近的 Lv15");
    check(engine.curveFor(46).level() == 75, "查询 Lv46 须匹配更近的 Lv75");
    check(engine.curveFor(Integer.MIN_VALUE).level() == 15, "极小等级须钳制并匹配 Lv15");
    check(engine.curveFor(Integer.MAX_VALUE).level() == 75, "极大等级须钳制并匹配 Lv75");

    ScaledCombatStats scaled =
        engine.scaleMember(1003L, 45, 75, 100.0, 50.0, 1000.0, 500.0, 20.0, 1.0, 1.0);
    check(scaled.dropProtected(), "Lv45 匹配到 Lv15 后缩放至 Lv75 必须启用掉落保护");
    check(scaled.attackPower() > 100.0, "Lv45->Lv75 不得误按 1.0x 错配，实际=" + scaled.attackPower());

    // 仅存在高等级键或仅存在低等级键的边界查找
    var highOnly = CrossLevelBalanceEngine.fromCurves(Map.of(50, curve(50, 10.0, 1.2)));
    check(highOnly.curveFor(20).level() == 50, "无更低键时应回退到最近的高等级键 Lv50");
    var lowOnly = CrossLevelBalanceEngine.fromCurves(Map.of(30, curve(30, 5.0, 1.1)));
    check(lowOnly.curveFor(70).level() == 30, "无更高键时应回退到最近的低等级键 Lv30");
  }

  private static void testFullLevelRangeMonotonicity() {
    Map<Integer, LevelCurve> full = new LinkedHashMap<>();
    for (int lv = CrossLevelBalanceEngine.MIN_LEVEL; lv <= CrossLevelBalanceEngine.MAX_LEVEL; lv++) {
      double progress = (lv - CrossLevelBalanceEngine.MIN_LEVEL) / 60.0;
      double powerScale = 1.0 + progress * 34.0;
      double speedScale = 1.0 + progress * 0.8;
      full.put(lv, curve(lv, powerScale, speedScale));
    }
    var engine = CrossLevelBalanceEngine.fromCurves(full);
    check(engine.levelCount() == 61, "全等级曲线应包含 Lv15..Lv75 共 61 级");

    double prevAtkUp = 0.0;
    double prevHpUp = 0.0;
    double prevAtkDown = Double.POSITIVE_INFINITY;
    for (int lv = CrossLevelBalanceEngine.MIN_LEVEL; lv <= CrossLevelBalanceEngine.MAX_LEVEL; lv++) {
      ScaledCombatStats up =
          engine.scaleMember(2000L + lv, 15, lv, 100.0, 50.0, 1000.0, 500.0, 20.0, 1.0, 1.0);
      check(Double.isFinite(up.attackPower()) && up.attackPower() >= prevAtkUp,
          "Lv15->Lv" + lv + " 攻击缩放须单调不减");
      check(Double.isFinite(up.maxHp()) && up.maxHp() >= prevHpUp,
          "Lv15->Lv" + lv + " 生命缩放须单调不减");
      prevAtkUp = up.attackPower();
      prevHpUp = up.maxHp();

      ScaledCombatStats down =
          engine.scaleMember(3000L + lv, lv, 75, 100.0, 50.0, 1000.0, 500.0, 20.0, 1.0, 1.0);
      check(Double.isFinite(down.attackPower()) && down.attackPower() <= prevAtkDown,
          "Lv" + lv + "->Lv75 攻击缩放须随原等级升高单调不增");
      prevAtkDown = down.attackPower();
    }
  }
}
