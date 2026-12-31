package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.feature.zenith.AltSquadCompanionService;
import org.jfzr.feature.zenith.AltSquadCompanionService.LootDrop;
import org.jfzr.feature.zenith.AltSquadCompanionService.MagnetResult;

/**
 * 红队回归测试：验证磁吸拾取 dropId 去重、非正 ID 过滤、防 int 溢出累加、
 * Math.hypot 远距溢出拦截以及坐骑压弯倾角有限性守卫。
 */
public final class L028MagnetLootMathTest {
  private static final double MAX_LEAN_RAD = Math.toRadians(38.0);

  public static void main(String[] args) {
    AltSquadCompanionService svc = new AltSquadCompanionService();
    testDuplicateDropIdReplay(svc);
    testInvalidDropIdsAndItems(svc);
    testItemCountOverflowClamping(svc);
    testHypotDistanceOverflowAndZeroRadius(svc);
    testMountLeanFinitenessGuard(svc);
    System.out.println("[PASS] L028MagnetLootMathTest 全部断言通过");
  }

  private static void testDuplicateDropIdReplay(AltSquadCompanionService svc) {
    List<LootDrop> replayDrops = List.of(
        new LootDrop(101L, 1.0, 1.0, 5),
        new LootDrop(101L, 1.0, 1.0, 5),
        new LootDrop(102L, 100.0, 100.0, 7),
        new LootDrop(102L, 2.0, 2.0, 7),
        new LootDrop(103L, 0.5, -0.5, 3),
        new LootDrop(101L, 0.0, 0.0, 99));
    MagnetResult result = svc.collectMagnetLoot(0.0, 0.0, 10.0, replayDrops);
    check(
        result.collectedDropIds().equals(List.of(101L, 102L, 103L)),
        "重复 dropId 重放必须按首次有效命中顺序幂等去重，实际=" + result.collectedDropIds());
    check(
        result.totalItems() == 15,
        "重复 dropId 仅计入一次道具数量，期望=15，实际=" + result.totalItems());
  }

  private static void testInvalidDropIdsAndItems(AltSquadCompanionService svc) {
    List<LootDrop> invalidDrops = new ArrayList<>();
    invalidDrops.add(null);
    invalidDrops.add(new LootDrop(0L, 0.0, 0.0, 10));
    invalidDrops.add(new LootDrop(-1L, 0.0, 0.0, 10));
    invalidDrops.add(new LootDrop(Long.MIN_VALUE, 0.0, 0.0, 10));
    invalidDrops.add(new LootDrop(201L, 0.0, 0.0, 0));
    invalidDrops.add(new LootDrop(202L, 0.0, 0.0, -5));
    invalidDrops.add(new LootDrop(203L, Double.NaN, 0.0, 3));
    invalidDrops.add(new LootDrop(204L, 0.0, Double.POSITIVE_INFINITY, 3));
    invalidDrops.add(new LootDrop(205L, Double.NEGATIVE_INFINITY, 0.0, 3));
    invalidDrops.add(new LootDrop(206L, 1.0, 1.0, 4));
    MagnetResult result = svc.collectMagnetLoot(0.0, 0.0, 5.0, invalidDrops);
    check(
        result.collectedDropIds().equals(List.of(206L)) && result.totalItems() == 4,
        "非法 dropId<=0、itemCount<=0 与非有限坐标必须跳过，实际=" + result);
  }

  private static void testItemCountOverflowClamping(AltSquadCompanionService svc) {
    List<LootDrop> hugeDrops = List.of(
        new LootDrop(301L, 0.0, 0.0, Integer.MAX_VALUE),
        new LootDrop(302L, 0.0, 0.0, Integer.MAX_VALUE),
        new LootDrop(303L, 0.0, 0.0, 100));
    MagnetResult result = svc.collectMagnetLoot(0.0, 0.0, 5.0, hugeDrops);
    check(
        result.collectedDropIds().equals(List.of(301L, 302L, 303L)),
        "大额掉落 ID 列表应完整保留，实际=" + result.collectedDropIds());
    check(
        result.totalItems() == Integer.MAX_VALUE,
        "多笔大额道具累加不得溢出回绕为负数，应钳制到 Integer.MAX_VALUE，实际="
            + result.totalItems());
  }

  private static void testHypotDistanceOverflowAndZeroRadius(AltSquadCompanionService svc) {
    List<LootDrop> farDrops = List.of(
        new LootDrop(401L, 1e250, 1e250, 9),
        new LootDrop(402L, 5e199, 5e199, 4));
    MagnetResult largeRadius = svc.collectMagnetLoot(0.0, 0.0, 1e200, farDrops);
    check(
        largeRadius.collectedDropIds().equals(List.of(402L)) && largeRadius.totalItems() == 4,
        "1e200 半径必须拦截 (1e250, 1e250) 远距掉落并保留半径内掉落，实际=" + largeRadius);

    List<LootDrop> oppositeExtreme = List.of(new LootDrop(403L, 1e308, 0.0, 6));
    MagnetResult oppositeResult = svc.collectMagnetLoot(-1e308, 0.0, 1e308, oppositeExtreme);
    check(
        oppositeResult.collectedDropIds().isEmpty() && oppositeResult.totalItems() == 0,
        "异号极大坐标差溢出 Infinity 时不得误命中有限半径，实际=" + oppositeResult);

    List<LootDrop> zeroDrops = List.of(
        new LootDrop(404L, 10.0, 20.0, 2),
        new LootDrop(405L, 10.0001, 20.0, 5));
    MagnetResult zeroRadius = svc.collectMagnetLoot(10.0, 20.0, 0.0, zeroDrops);
    check(
        zeroRadius.collectedDropIds().equals(List.of(404L)) && zeroRadius.totalItems() == 2,
        "magnetRadius == 0.0 必须精确命中同坐标掉落，实际=" + zeroRadius);
  }

  private static void testMountLeanFinitenessGuard(AltSquadCompanionService svc) {
    double[] zeroCases = {
      svc.computeMountLeanRadians(Double.NaN, 0.05, 9.80665),
      svc.computeMountLeanRadians(Double.POSITIVE_INFINITY, 0.05, 9.80665),
      svc.computeMountLeanRadians(Double.NEGATIVE_INFINITY, 0.05, 9.80665),
      svc.computeMountLeanRadians(12.0, Double.NaN, 9.80665),
      svc.computeMountLeanRadians(12.0, Double.POSITIVE_INFINITY, 9.80665),
      svc.computeMountLeanRadians(12.0, Double.NEGATIVE_INFINITY, 9.80665),
      svc.computeMountLeanRadians(1e200, 0.0, 9.80665)
    };
    for (int i = 0; i < zeroCases.length; i++) {
      check(
          Double.isFinite(zeroCases[i]) && zeroCases[i] == 0.0,
          "非有限输入或 Infinity*0 必须安全返回 0.0，用例=" + i + "，实际=" + zeroCases[i]);
    }

    double expectedNormal = svc.computeMountLeanRadians(12.0, 0.06, 9.80665);
    check(
        Double.isFinite(expectedNormal) && expectedNormal > 0.3 && expectedNormal <= MAX_LEAN_RAD,
        "正常物理参数倾角应保持在有效范围内，实际=" + expectedNormal);

    double nanGravity = svc.computeMountLeanRadians(12.0, 0.06, Double.NaN);
    double infGravity = svc.computeMountLeanRadians(12.0, 0.06, Double.POSITIVE_INFINITY);
    double lowGravity = svc.computeMountLeanRadians(12.0, 0.06, 0.0);
    check(
        Double.compare(nanGravity, expectedNormal) == 0
            && Double.compare(infGravity, expectedNormal) == 0
            && Double.compare(lowGravity, expectedNormal) == 0,
        "非有限或过小 gravityMps2 必须回退默认重力 9.80665");

    double clampedPos = svc.computeMountLeanRadians(1e200, 1.0, 9.80665);
    double clampedNeg = svc.computeMountLeanRadians(1e200, -1.0, 9.80665);
    check(
        Double.isFinite(clampedPos) && Double.compare(clampedPos, MAX_LEAN_RAD) == 0
            && Double.isFinite(clampedNeg) && Double.compare(clampedNeg, -MAX_LEAN_RAD) == 0,
        "大有限速度与曲率溢出时应安全钳制在 [-38°, +38°]");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
