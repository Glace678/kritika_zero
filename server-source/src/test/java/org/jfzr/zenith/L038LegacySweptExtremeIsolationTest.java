// 【模块职责】验证 LegacySweptScene 构建期隔离极端障碍物后的联合查询正确性、并列次序与性能不退化。
// 【上游入口与下游输出】直接调用 LegacySweptScene 与 SweptColliderCCD.first 对照结果，并压测 5 万体受污染场景延迟。
// 【线程模型与不变量】单线程确定性回归夹具；所有查询结果须与 SweptColliderCCD.first 逐字段相等。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 LegacySweptScene 后运行 javac -Xlint:all -Werror 与 java org.jfzr.zenith.L038LegacySweptExtremeIsolationTest。

package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.Vec;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.physics.geometry.SahBvh;

/**
 * 覆盖 LegacySweptScene 极端障碍物隔离的回归测试：
 * 1) 混合普通与极端障碍物（含同时间 t、同 ID / 异 ID 并列）与 SweptColliderCCD.first 严格等价；
 * 2) N=50000 普通障碍物 + 1 个 2e150 极端盒场景查询耗时保持微秒级且 <= 纯普通场景 3 倍；
 * 3) 极端查询输入（origin / delta / half > 1e150）安全回退全量扫描并给出一致结果；
 * 4) 全普通、全极端与空场景的 workspace() 及查询语义完整。
 */
public final class L038LegacySweptExtremeIsolationTest {
    private static final int LARGE_NORMAL_COUNT = 50_000;
    private static final double EXTREME_COORD = 2e150;

    private L038LegacySweptExtremeIsolationTest() {
    }

    public static void main(String[] args) {
        verifyMixedSameTimeAndTieOrder();
        verifyAllExtremeAndEmptyScenes();
        verifyExtremeQueryFallback();
        verifyLargeScaleContaminatedLatency();
        System.out.println("L038LegacySweptExtremeIsolationTest PASSED");
    }

    private static void verifyMixedSameTimeAndTieOrder() {
        // 情况 A: 普通盒在原始列表靠前，极端盒在后，同时间 t=0.5 且同 ID=7，不同法向/形状
        // 注意 SweptColliderCCD 在 t 与 id 均相等时保留先出现的元素（index 更小）
        List<Box> normalFirst = List.of(
                new Box(7, new Vec(2.0, -1.0, -1.0), new Vec(3.0, 1.0, 1.0)),
                new Box(7, new Vec(2.0, -1.0, -1.0), new Vec(EXTREME_COORD, 1.0, 1.0)),
                new Box(9, new Vec(5.0, -1.0, -1.0), new Vec(6.0, 1.0, 1.0)));
        assertSceneParity("normalFirst_sameId_tie", normalFirst,
                new Vec(0.0, 0.0, 0.0), new Vec(4.0, 0.0, 0.0), Vec.ZERO);

        // 情况 B: 极端盒在原始列表靠前，普通盒在后，同时间 t=0.0（起点包含）且同 ID=7，不同 MTV 法向
        // 极端盒 x 方向距离 0.5，y 方向距离 0.2 -> MTV 法向 (0, -1, 0)
        // 普通盒 x 方向距离 0.1，y 方向距离 1.0 -> MTV 法向 (-1, 0, 0)
        List<Box> extremeFirstSameId = List.of(
                new Box(7, new Vec(-0.5, -0.2, -1.0), new Vec(EXTREME_COORD, 2.0, 1.0)),
                new Box(7, new Vec(-0.1, -1.0, -1.0), new Vec(2.0, 1.0, 1.0)));
        assertSceneParity("extremeFirst_sameId_mtvTie", extremeFirstSameId,
                new Vec(0.0, 0.0, 0.0), new Vec(1.0, 0.0, 0.0), Vec.ZERO);

        // 情况 C: 普通盒在原始列表靠前，极端盒在后，同时间 t=0.0 且同 ID=7，不同 MTV 法向
        List<Box> normalFirstSameIdMtv = List.of(
                new Box(7, new Vec(-0.1, -1.0, -1.0), new Vec(2.0, 1.0, 1.0)),
                new Box(7, new Vec(-0.5, -0.2, -1.0), new Vec(EXTREME_COORD, 2.0, 1.0)));
        assertSceneParity("normalFirst_sameId_mtvTie", normalFirstSameIdMtv,
                new Vec(0.0, 0.0, 0.0), new Vec(1.0, 0.0, 0.0), Vec.ZERO);

        // 情况 D: 极端盒 ID 更小但在后，同时间 t=0.5 必须由更小 ID 胜出
        List<Box> smallerIdExtremeWins = List.of(
                new Box(20, new Vec(2.0, -1.0, -1.0), new Vec(3.0, 1.0, 1.0)),
                new Box(5, new Vec(2.0, -1.0, -1.0), new Vec(EXTREME_COORD, 1.0, 1.0)));
        assertSceneParity("smallerId_extremeWins", smallerIdExtremeWins,
                new Vec(0.0, 0.0, 0.0), new Vec(4.0, 0.0, 0.0), Vec.ZERO);

        // 情况 E: 普通盒 ID 更小但在后，同时间 t=0.5 必须由更小 ID 胜出
        List<Box> smallerIdNormalWins = List.of(
                new Box(20, new Vec(2.0, -1.0, -1.0), new Vec(EXTREME_COORD, 1.0, 1.0)),
                new Box(5, new Vec(2.0, -1.0, -1.0), new Vec(3.0, 1.0, 1.0)));
        assertSceneParity("smallerId_normalWins", smallerIdNormalWins,
                new Vec(0.0, 0.0, 0.0), new Vec(4.0, 0.0, 0.0), Vec.ZERO);

        // 情况 F: 极端盒更早命中 vs 普通盒更早命中 vs 均未命中
        List<Box> mixedDistances = List.of(
                new Box(1, new Vec(10.0, -1.0, -1.0), new Vec(12.0, 1.0, 1.0)),
                new Box(2, new Vec(4.0, -1.0, -1.0), new Vec(EXTREME_COORD, 1.0, 1.0)),
                new Box(3, new Vec(2.0, 5.0, -1.0), new Vec(3.0, 6.0, 1.0)));
        assertSceneParity("extremeCloser", mixedDistances,
                new Vec(0.0, 0.0, 0.0), new Vec(20.0, 0.0, 0.0), new Vec(0.5, 0.5, 0.5));
        assertSceneParity("normalCloserY", mixedDistances,
                new Vec(2.5, 2.0, 0.0), new Vec(0.0, 5.0, 0.0), Vec.ZERO);
        assertSceneParity("bothMiss", mixedDistances,
                new Vec(0.0, -10.0, 0.0), new Vec(5.0, 0.0, 0.0), new Vec(0.2, 0.2, 0.2));
    }

    private static void verifyAllExtremeAndEmptyScenes() {
        List<Box> allExtreme = List.of(
                new Box(11, new Vec(-EXTREME_COORD, -1.0, -1.0), new Vec(-EXTREME_COORD + 1e140, 1.0, 1.0)),
                new Box(12, new Vec(2.0, -1.0, -1.0), new Vec(EXTREME_COORD, 1.0, 1.0)));
        LegacySweptScene extremeScene = new LegacySweptScene(allExtreme);
        SahBvh.Workspace extremeWork = extremeScene.workspace();
        check(extremeWork != null, "全极端场景 workspace() 不应为 null");
        assertQueryParity("allExtreme_hit", allExtreme, extremeScene, extremeWork,
                new Vec(0.0, 0.0, 0.0), new Vec(5.0, 0.0, 0.0), new Vec(0.25, 0.25, 0.25));
        assertQueryParity("allExtreme_miss", allExtreme, extremeScene, extremeWork,
                new Vec(0.0, 10.0, 0.0), new Vec(5.0, 0.0, 0.0), Vec.ZERO);

        List<Box> empty = List.of();
        LegacySweptScene emptyScene = new LegacySweptScene(empty);
        SahBvh.Workspace emptyWork = emptyScene.workspace();
        check(emptyWork != null, "空场景 workspace() 不应为 null");
        Hit emptyHit = emptyScene.first(Vec.ZERO, new Vec(1.0, 0.0, 0.0), Vec.ZERO, emptyWork);
        check(emptyHit == null, "空场景查询应返回 null: " + emptyHit);
    }

    private static void verifyExtremeQueryFallback() {
        List<Box> mixed = List.of(
                new Box(1, new Vec(1.0, -1.0, -1.0), new Vec(2.0, 1.0, 1.0)),
                new Box(2, new Vec(9e307, -1.0, -1.0), new Vec(1e308, 1.0, 1.0)),
                new Box(3, new Vec(-1e308, -1.0, -1.0), new Vec(-9e307, 1.0, 1.0)));
        LegacySweptScene scene = new LegacySweptScene(mixed);
        SahBvh.Workspace work = scene.workspace();

        // 极端 origin + 极端 delta
        assertQueryParity("extremeOriginDelta_hitNormal", mixed, scene, work,
                new Vec(-1e308, 0.0, 0.0), new Vec(1.5e308, 0.0, 0.0), Vec.ZERO);
        // 极端 delta（常规 origin）
        assertQueryParity("extremeDelta_hitFar", mixed, scene, work,
                new Vec(5.0, 0.0, 0.0), new Vec(1e308, 0.0, 0.0), Vec.ZERO);
        // 极端 half
        assertQueryParity("extremeHalf", mixed, scene, work,
                new Vec(0.0, 0.0, 0.0), new Vec(1.0, 0.0, 0.0), new Vec(EXTREME_COORD, 0.5, 0.5));
        // 极端 origin 未命中
        assertQueryParity("extremeOrigin_miss", mixed, scene, work,
                new Vec(EXTREME_COORD, 100.0, 0.0), new Vec(1.0, 0.0, 0.0), Vec.ZERO);
    }

    private static void verifyLargeScaleContaminatedLatency() {
        List<Box> pureNormal = buildGridScene(LARGE_NORMAL_COUNT);
        List<Box> contaminated = new ArrayList<>(LARGE_NORMAL_COUNT + 1);
        contaminated.addAll(pureNormal);
        contaminated.add(new Box(LARGE_NORMAL_COUNT + 100,
                new Vec(EXTREME_COORD, EXTREME_COORD, EXTREME_COORD),
                new Vec(EXTREME_COORD + 1e140, EXTREME_COORD + 1e140, EXTREME_COORD + 1e140)));

        LegacySweptScene pureScene = new LegacySweptScene(pureNormal);
        LegacySweptScene contaminatedScene = new LegacySweptScene(contaminated);
        SahBvh.Workspace pureWork = pureScene.workspace();
        SahBvh.Workspace contaminatedWork = contaminatedScene.workspace();

        Vec half = new Vec(0.25, 0.25, 0.25);
        int sampleQueries = 64;
        Vec[] origins = new Vec[sampleQueries];
        Vec[] deltas = new Vec[sampleQueries];
        for (int i = 0; i < sampleQueries; i++) {
            int row = (i * 7) % 250;
            int col = (i * 11) % 200;
            origins[i] = new Vec(col * 4.0 - 1.5, row * 4.0 + 0.5, 0.5);
            deltas[i] = new Vec(3.0, 0.0, 0.0);
        }

        // 抽样校验 5 万体受污染场景与全量 SweptColliderCCD.first 完全一致
        for (int i = 0; i < 8; i++) {
            assertQueryParity("large50k_q" + i, contaminated, contaminatedScene, contaminatedWork,
                    origins[i], deltas[i], half);
        }

        // 预热 JIT
        long sink = runQueryLoop(pureScene, pureWork, origins, deltas, half, 4_000)
                + runQueryLoop(contaminatedScene, contaminatedWork, origins, deltas, half, 4_000);

        int measureQueries = 10_000;
        long pureStart = System.nanoTime();
        sink += runQueryLoop(pureScene, pureWork, origins, deltas, half, measureQueries);
        long pureNs = System.nanoTime() - pureStart;

        long contamStart = System.nanoTime();
        sink += runQueryLoop(contaminatedScene, contaminatedWork, origins, deltas, half, measureQueries);
        long contamNs = System.nanoTime() - contamStart;

        double pureUs = (double) pureNs / measureQueries / 1_000.0;
        double contamUs = (double) contamNs / measureQueries / 1_000.0;
        double ratio = contamUs / Math.max(pureUs, 1e-6);
        System.out.printf("50k benchmark (sink=%d): pure=%.2f us/query, contaminated=%.2f us/query, ratio=%.2fx%n",
                sink, pureUs, contamUs, ratio);

        check(contamUs < 50.0,
                "50k 受污染场景单次查询耗时过高: " + contamUs + " us/query (要求 < 50 us)");
        check(ratio <= 3.0,
                "50k 受污染场景耗时退化超 3 倍: pure=" + pureUs + " us, contaminated=" + contamUs
                        + " us, ratio=" + ratio + "x");
    }

    private static long runQueryLoop(LegacySweptScene scene, SahBvh.Workspace workspace,
                                     Vec[] origins, Vec[] deltas, Vec half, int rounds) {
        long sink = 0;
        int mask = origins.length - 1;
        for (int r = 0; r < rounds; r++) {
            int q = r & mask;
            Hit h = scene.first(origins[q], deltas[q], half, workspace);
            if (h != null) {
                sink += h.id();
            }
        }
        return sink;
    }

    private static List<Box> buildGridScene(int count) {
        List<Box> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int col = i % 200;
            int row = i / 200;
            double x = col * 4.0;
            double y = row * 4.0;
            boxes.add(new Box(i, new Vec(x, y, 0.0), new Vec(x + 1.0, y + 1.0, 1.0)));
        }
        return boxes;
    }

    private static void assertSceneParity(String label, List<Box> boxes, Vec origin, Vec delta, Vec half) {
        LegacySweptScene scene = new LegacySweptScene(boxes);
        assertQueryParity(label, boxes, scene, scene.workspace(), origin, delta, half);
    }

    private static void assertQueryParity(String label, List<Box> boxes, LegacySweptScene scene,
                                          SahBvh.Workspace workspace, Vec origin, Vec delta, Vec half) {
        Hit expected = SweptColliderCCD.first(origin, delta, half, boxes);
        Hit actual = scene.first(origin, delta, half, workspace);
        check(Objects.equals(expected, actual),
                label + " 命中不一致: expected=" + expected + " actual=" + actual);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
