// 【模块职责】验证 NavTerrain 网格间距容差比较、地床高程有限性前置校验与空窗口拒绝契约。
// 【上游入口与下游输出】直接构造非二进制步长与极值水区调用 NavTerrain.fromZones、locateZone 和 open。
// 【线程模型与不变量】单线程独立内存夹具，不依赖外部导航文件或系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 NavTerrain 间距容差或 tryRectangle 校验后重跑本用例。

package org.jfzr.zenith;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.fluid.NavTerrain;

public final class L040NavTerrainGridToleranceTest {
    private static final String MAP = "L040NavTerrainFixture";
    private static final double DEPTH = 0.4;

    private L040NavTerrainGridToleranceTest() {
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        testDecimalSpacingOffsetTilesAccepted();
        testInconsistentSpacingRejected();
        testOverflowBedRejectedInFromZones();
        testNullWindowRejectedInOpen();
        System.out.println("{\"case\":\"l040_navterrain_grid_tolerance\",\"passed\":true}");
    }

    private static void testDecimalSpacingOffsetTilesAccepted() {
        Zone origin = rectZone(0.0, 0.0, 0.3, 0.3, 0.0, DEPTH);
        Zone offsetX = rectZone(30.0, 0.0, 30.3, 0.3, 0.0, DEPTH);
        Zone offsetZ = rectZone(0.0, 30.0, 0.3, 30.3, 0.0, DEPTH);

        check((30.3 - 30.0) != 0.3, "expected IEEE-754 drift at 30.0..30.3 for 0.3m spacing");

        NavTerrain terrain = NavTerrain.fromZones(List.of(origin, offsetX, offsetZ));
        check(terrain.zoneCount() == 3, "expected 3 zones accepted");

        NavTerrain.LocatedCell locatedOrigin = terrain.locateZone(origin, 64, 64)
                .orElseThrow(() -> new AssertionError("origin 0.0..0.3 tile must be located"));
        check(locatedOrigin.window().firstColumn() == 0 && locatedOrigin.localX() == 0
                && locatedOrigin.window().firstRow() == 0 && locatedOrigin.localY() == 0,
                "unexpected origin location: " + locatedOrigin);

        NavTerrain.LocatedCell locatedX = terrain.locateZone(offsetX, 64, 64)
                .orElseThrow(() -> new AssertionError("offset 30.0..30.3 x-tile must be located"));
        check(locatedX.window().firstColumn() == 64 && locatedX.localX() == 36
                && locatedX.window().firstRow() == 0 && locatedX.localY() == 0,
                "unexpected offsetX location: " + locatedX);

        NavTerrain.LocatedCell locatedZ = terrain.locateZone(offsetZ, 64, 64)
                .orElseThrow(() -> new AssertionError("offset 30.0..30.3 z-tile must be located"));
        check(locatedZ.window().firstColumn() == 0 && locatedZ.localX() == 0
                && locatedZ.window().firstRow() == 64 && locatedZ.localY() == 36,
                "unexpected offsetZ location: " + locatedZ);

        NavTerrain.Patch patch = terrain.open(locatedX.window());
        check(patch.activeCells() == 1, "expected 1 active cell in offsetX window");
    }

    private static void testInconsistentSpacingRejected() {
        Zone tile03 = rectZone(0.0, 0.0, 0.3, 0.3, 0.0, DEPTH);
        Zone tile05x = rectZone(0.3, 0.0, 0.8, 0.3, 0.0, DEPTH);
        Zone tile05z = rectZone(0.0, 0.3, 0.3, 0.8, 0.0, DEPTH);

        expectIllegalArgument(
                () -> NavTerrain.fromZones(List.of(tile03, tile05x)),
                "Inconsistent tile spacing within a water layer",
                "mismatched dx 0.3m vs 0.5m");
        expectIllegalArgument(
                () -> NavTerrain.fromZones(List.of(tile03, tile05z)),
                "Inconsistent tile spacing within a water layer",
                "mismatched dz 0.3m vs 0.5m");

        NavTerrain terrain = NavTerrain.fromZones(List.of(tile03));
        check(terrain.locateZone(tile05x, 64, 64).equals(Optional.empty()),
                "locateZone must reject mismatched dx spacing");
        check(terrain.locateZone(tile05z, 64, 64).equals(Optional.empty()),
                "locateZone must reject mismatched dz spacing");
    }

    private static void testOverflowBedRejectedInFromZones() {
        Zone overflowBed = rectZone(0.0, 0.0, 1.0, 1.0, -1e308, 1e308);
        expectIllegalArgument(
                () -> NavTerrain.fromZones(List.of(overflowBed)),
                "Malformed rectangular nav-v2 terrain tile",
                "bed elevation overflow must fail in fromZones");

        Zone valid = rectZone(0.0, 0.0, 1.0, 1.0, 0.0, DEPTH);
        NavTerrain terrain = NavTerrain.fromZones(List.of(valid));
        check(terrain.locateZone(overflowBed, 64, 64).isEmpty(),
                "locateZone must return empty for overflow bed tile");
    }

    private static void testNullWindowRejectedInOpen() {
        NavTerrain terrain = NavTerrain.fromZones(List.of(rectZone(0.0, 0.0, 1.0, 1.0, 0.0, DEPTH)));
        expectIllegalArgument(
                () -> terrain.open(null),
                "Window required",
                "open(null) must throw IllegalArgumentException");
    }

    private static Zone rectZone(double x0, double z0, double x1, double z1, double surfaceY, double depth) {
        return new Zone(MAP, List.of(
                new Vec(x0, depth, z0),
                new Vec(x1, depth, z0),
                new Vec(x1, depth, z1),
                new Vec(x0, depth, z1)),
                surfaceY, 1.2, 0.3);
    }

    private static void expectIllegalArgument(Runnable action, String expectedMessage, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException ex) {
            if (!expectedMessage.equals(ex.getMessage())) {
                throw new AssertionError(label + ": expected '" + expectedMessage + "' got '" + ex.getMessage() + "'");
            }
            return;
        }
        throw new AssertionError(label + ": expected IllegalArgumentException");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
