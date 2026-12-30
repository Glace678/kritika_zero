// 【模块职责】验证 NavTerrain 窗口定位与 LiveWaterPatches 格内寻址在十进制与窗口边界的对齐一致性。
// 【上游入口与下游输出】直接构造矩形水区并经 ServerPhysicsWorld.observe 与 LiveWaterPatches 断言零异常与格点命中。
// 【线程模型与不变量】单线程独立临时文件与系统属性；只验证几何格点对齐与波浪交互，不依赖私有资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 NavTerrain 容差或 LiveWaterPatches 寻址后必须重跑本用例。

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Event;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.fluid.LiveWaterPatches;
import org.jfzr.physics.fluid.NavTerrain;
import org.jfzr.physics.fluid.WaterInteraction;

public final class Phase10FluidGridAlignmentRegression {
    private static final long START = 1_000_000_000L;
    private static final String MAP = "FluidGridAlignmentFixture";
    private static final double DEPTH = 0.4;

    private Phase10FluidGridAlignmentRegression() {
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        testWestWindowBoundaryDecimalSpacing();
        testSouthWindowBoundaryDecimalSpacing();
        testInteriorCellEdgeAddressing();
        testPowerOfTwoSpacingWithToleranceDrift();
        testUnregisteredAndNonRectangularZones();
        testPureCoordinateLocateTolerance();
        testNonFiniteBedRejectedAtLoadTime();
        testUniformNonDyadicSpacingLoadedAndLocated();
        testInconsistentSpacingStillRejected();
        System.out.println("{\"case\":\"fluid_grid_alignment\",\"passed\":true}");
    }

    private static void testWestWindowBoundaryDecimalSpacing() throws Exception {
        Zone westEdge = rectZone(MAP, 19.2, 0.0, 19.5, 0.3);
        double dx = 19.5 - 19.2;
        check(19.2 / dx < 64.0 && Math.rint(19.2 / dx) == 64.0, "expected decimal division below 64");

        NavTerrain terrain = NavTerrain.fromZones(List.of(westEdge));
        NavTerrain.LocatedCell located = terrain.locateZone(westEdge, 64, 64)
                .orElseThrow(() -> new AssertionError("locateZone must find westEdge"));
        check(located.window().firstColumn() == 64 && located.localX() == 0 && located.localY() == 0,
                "expected window col=64 localX=0 localY=0, got " + located);
        LiveWaterPatches live = new LiveWaterPatches(terrain, 2);
        Vec point = new Vec(19.20000000000002, 0.0, 0.15);
        check(westEdge.wade(point), "west boundary point must be inside zone");

        LiveWaterPatches.ContactResult contact = live.contact(
                westEdge, point, new Vec(4.0, 0.0, 0.0), WaterInteraction.Action.STEP, START)
                .orElseThrow(() -> new AssertionError("expected contact on west window boundary"));
        double expectedCenterX = (64 + 0.5) * dx;
        check(Math.abs(contact.sample().x() - expectedCenterX) < 1e-12,
                "expected localX=0 at col=64, got sample x=" + contact.sample().x());
        Optional<LiveWaterPatches.NormalSample> sample = live.sample(westEdge, point);
        check(sample.isPresent(), "expected non-empty sample on west window boundary");
        check(Math.abs(sample.get().x() - expectedCenterX) < 1e-12, "sample center mismatch on west edge");

        verifyServerPhysicsWorldObserve(westEdge, point);
    }

    private static void verifyServerPhysicsWorldObserve(Zone westEdge, Vec point) throws Exception {
        Path tempDir = Files.createTempDirectory("fluid-grid-align-");
        Path navFile = tempDir.resolve("west-edge-nav.json");
        String json = """
                {"zones":[{"map":"%s","surfaceY":0.0,"limit":1.2,"drag":0.3,
                 "depth":[0.4,0.4,0.4,0.4],
                 "polygon":[[19.2,0.0],[19.5,0.0],[19.5,0.3],[19.2,0.3]]}]}
                """.formatted(westEdge.map());
        Files.writeString(navFile, json);

        String prevPhysics = System.getProperty("jfzr.p9.physics");
        String prevFluid = System.getProperty("jfzr.p10.fluid");
        String prevNav = System.getProperty("jfzr.p9.waterNav");
        try {
            System.setProperty("jfzr.p9.physics", "true");
            System.setProperty("jfzr.p10.fluid", "true");
            System.setProperty("jfzr.p9.waterNav", navFile.toString());
            ServerPhysicsWorld world = ServerPhysicsWorld.configured();
            world.observe(7, westEdge.map(), new Vec(18.9, 0.0, 0.15), START);
            world.observe(7, westEdge.map(), point, START + 100_000_000L);
            check(!world.drainWaveContacts().isEmpty(), "ServerPhysicsWorld.observe should record wave contact");
        } finally {
            restoreProperty("jfzr.p9.physics", prevPhysics);
            restoreProperty("jfzr.p10.fluid", prevFluid);
            restoreProperty("jfzr.p9.waterNav", prevNav);
            Files.deleteIfExists(navFile);
            Files.deleteIfExists(tempDir);
        }
    }

    private static void testSouthWindowBoundaryDecimalSpacing() {
        Zone southEdge = rectZone(MAP, 0.0, 19.2, 0.3, 19.5);
        double dz = 19.5 - 19.2;
        check(19.2 / dz < 64.0 && Math.rint(19.2 / dz) == 64.0, "expected decimal division below 64 on z");

        NavTerrain terrain = NavTerrain.fromZones(List.of(southEdge));
        LiveWaterPatches live = new LiveWaterPatches(terrain, 2);
        Vec point = new Vec(0.15, 0.0, 19.20000000000002);
        check(southEdge.wade(point), "south boundary point must be inside zone");

        LiveWaterPatches.ContactResult contact = live.contact(
                southEdge, point, new Vec(0.0, 0.0, 4.0), WaterInteraction.Action.STEP, START)
                .orElseThrow(() -> new AssertionError("expected contact on south window boundary"));
        double expectedCenterZ = (64 + 0.5) * dz;
        check(Math.abs(contact.sample().z() - expectedCenterZ) < 1e-12,
                "expected localY=0 at row=64, got sample z=" + contact.sample().z());
        check(live.sample(southEdge, point).isPresent(), "expected non-empty sample on south window boundary");
    }

    private static void testInteriorCellEdgeAddressing() {
        Zone col64 = rectZone(MAP, 19.2, 0.0, 19.5, 0.3);
        double dx = 19.5 - 19.2;
        Zone col65 = rectZone(MAP, 19.5, 0.0, 19.5 + dx, 0.3);

        NavTerrain terrain = NavTerrain.fromZones(List.of(col64, col65));
        LiveWaterPatches live = new LiveWaterPatches(terrain, 2);
        Vec point = new Vec(19.50000000000002, 0.0, 0.15);
        check(col65.wade(point), "interior edge point must be inside col65");

        LiveWaterPatches.ContactResult contact = live.contact(
                col65, point, new Vec(4.0, 0.0, 0.0), WaterInteraction.Action.STEP, START)
                .orElseThrow(() -> new AssertionError("expected contact on col65 interior edge"));
        double expectedCenterX = (65 + 0.5) * dx;
        check(Math.abs(contact.sample().x() - expectedCenterX) < 1e-12,
                "expected localX=1 at col=65, got sample x=" + contact.sample().x());
        Optional<LiveWaterPatches.NormalSample> sample = live.sample(col65, point);
        check(sample.isPresent() && Math.abs(sample.get().x() - expectedCenterX) < 1e-12,
                "expected sample at localX=1 for col=65");
    }

    private static void testPowerOfTwoSpacingWithToleranceDrift() {
        double perturbedX = 64.0 - 5e-8;
        Zone boundary = rectZone(MAP, perturbedX, 0.0, perturbedX + 1.0, 1.0);

        NavTerrain terrain = NavTerrain.fromZones(List.of(boundary));
        LiveWaterPatches live = new LiveWaterPatches(terrain, 2);
        Vec point = new Vec(perturbedX + 1e-9, 0.0, 0.5);
        check(boundary.wade(point), "perturbed boundary point must be inside zone");

        Event enter = new Event(1, "enter", "splash", point, DEPTH, 4.0);
        LiveWaterPatches.ContactResult contact = live.onEvent(enter, boundary, new Vec(5.0, 0.0, 0.0), START)
                .orElseThrow(() -> new AssertionError("expected wave contact on perturbed dx=1.0 boundary"));
        check(contact.exchange().reactionX() < 0.0, "expected opposite wave reaction");
        check(Math.abs(contact.sample().x() - 64.5) < 1e-12, "expected col=64 center at 64.5");
        check(live.sample(boundary, point).isPresent(), "expected non-empty sample on perturbed boundary");
    }

    private static void testUnregisteredAndNonRectangularZones() {
        Zone registered = rectZone(MAP, 0.0, 0.0, 1.0, 1.0);
        Zone unregistered = rectZone(MAP, 10.0, 0.0, 11.0, 1.0);
        Zone triangle = new Zone(MAP, List.of(
                new Vec(0.0, DEPTH, 0.0), new Vec(2.0, DEPTH, 0.0), new Vec(0.0, DEPTH, 2.0)),
                0.0, 1.2, 0.3);

        NavTerrain terrain = NavTerrain.fromZones(List.of(registered));
        LiveWaterPatches live = new LiveWaterPatches(terrain, 2);
        Vec triPoint = new Vec(0.5, 0.0, 0.5);
        Vec unregPoint = new Vec(10.5, 0.0, 0.5);

        check(live.contact(triangle, triPoint, new Vec(4.0, 0.0, 0.0), WaterInteraction.Action.STEP, START).isEmpty(),
                "non-rectangular zone must safely return empty");
        check(live.sample(triangle, triPoint).isEmpty(), "non-rectangular sample must return empty");
        check(live.contact(unregistered, unregPoint, new Vec(4.0, 0.0, 0.0), WaterInteraction.Action.STEP, START)
                .isEmpty(), "unregistered zone must safely return empty");
        check(live.sample(unregistered, unregPoint).isEmpty(), "unregistered sample must return empty");
        check(live.stats().residentPatches() == 0, "rejected zones must not allocate resident patches");
    }

    private static void testPureCoordinateLocateTolerance() {
        Zone westEdge = rectZone(MAP, 19.2, 0.0, 19.5, 0.3);
        NavTerrain terrain = NavTerrain.fromZones(List.of(westEdge));
        NavTerrain.LayerKey key = new NavTerrain.LayerKey(MAP, 0.0);

        NavTerrain.Window snapped = terrain.locate(key, 19.2, 0.15, 64, 64);
        check(snapped.firstColumn() == 64 && snapped.firstRow() == 0,
                "locate should snap 19.2 to window col=64, got " + snapped.firstColumn());

        NavTerrain.Window insideCol64 = terrain.locate(key, 19.2 + 1e-8, 0.15, 64, 64);
        check(insideCol64.firstColumn() == 64, "normal point inside col=64 must remain in col=64");
    }

    private static void testNonFiniteBedRejectedAtLoadTime() {
        Zone overflowBed = new Zone(MAP, List.of(
                new Vec(0.0, 1e308, 0.0),
                new Vec(1.0, 1e308, 0.0),
                new Vec(1.0, 1e308, 1.0),
                new Vec(0.0, 1e308, 1.0)),
                -1e308, 1.2, 0.3);
        boolean rejected = false;
        try {
            NavTerrain.fromZones(List.of(overflowBed));
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        check(rejected, "non-finite bed elevation (y=-1e308, depth=1e308) must be rejected in fromZones");

        NavTerrain valid = NavTerrain.fromZones(List.of(rectZone(MAP, 0.0, 0.0, 1.0, 1.0)));
        check(valid.locateZone(overflowBed, 64, 64).isEmpty(),
                "locateZone must return empty for zone with non-finite bed elevation");
    }

    private static void testUniformNonDyadicSpacingLoadedAndLocated() {
        Zone origin = rectZone(MAP, 0.0, 0.0, 0.3, 0.3);
        Zone farAligned = rectZone(MAP, 99.9, 0.0, 100.2, 0.3);
        Zone veryFarAligned = rectZone(MAP, 300.0, 99.9, 300.3, 100.2);
        check((100.2 - 99.9) != (0.3 - 0.0), "expected IEEE-754 subtraction drift for 0.3m grid at x=99.9");
        check((300.3 - 300.0) != (0.3 - 0.0), "expected IEEE-754 subtraction drift for 0.3m grid at x=300.0");

        NavTerrain terrain = NavTerrain.fromZones(List.of(origin, farAligned, veryFarAligned));
        NavTerrain.LocatedCell locatedOrigin = terrain.locateZone(origin, 64, 64)
                .orElseThrow(() -> new AssertionError("locateZone must find origin 0.3m tile"));
        check(locatedOrigin.window().firstColumn() == 0 && locatedOrigin.localX() == 0 && locatedOrigin.localY() == 0,
                "unexpected origin location: " + locatedOrigin);

        NavTerrain.LocatedCell locatedFar = terrain.locateZone(farAligned, 64, 64)
                .orElseThrow(() -> new AssertionError("locateZone must find far 0.3m tile [99.9, 100.2]"));
        check(locatedFar.window().firstColumn() == 320 && locatedFar.localX() == 13 && locatedFar.localY() == 0,
                "expected col=333 (window=320, localX=13, localY=0), got " + locatedFar);

        NavTerrain.LocatedCell locatedVeryFar = terrain.locateZone(veryFarAligned, 64, 64)
                .orElseThrow(() -> new AssertionError("locateZone must find [300.0, 300.3]x[99.9, 100.2] tile"));
        check(locatedVeryFar.window().firstColumn() == 960 && locatedVeryFar.localX() == 40
                && locatedVeryFar.window().firstRow() == 320 && locatedVeryFar.localY() == 13,
                "expected col=1000 row=333, got " + locatedVeryFar);

        LiveWaterPatches live = new LiveWaterPatches(terrain, 2);
        Vec point = new Vec(100.05, 0.0, 0.15);
        check(live.contact(farAligned, point, new Vec(4.0, 0.0, 0.0), WaterInteraction.Action.STEP, START).isPresent(),
                "expected wave contact on far 0.3m tile");
    }

    private static void testInconsistentSpacingStillRejected() {
        Zone tile03 = rectZone(MAP, 0.0, 0.0, 0.3, 0.3);
        Zone tile05 = rectZone(MAP, 0.0, 0.0, 0.5, 0.5);
        expectInconsistentSpacing(tile03, tile05, "0.3m vs 0.5m");

        NavTerrain terrain = NavTerrain.fromZones(List.of(tile03));
        check(terrain.locateZone(tile05, 64, 64).isEmpty(),
                "locateZone must reject zone with mismatched spacing (0.5m in 0.3m layer)");

        Zone smallA = rectZone(MAP, 0.0, 0.0, 1e-3, 1e-3);
        Zone smallB = rectZone(MAP, 1e-3, 0.0, 2e-3 + 1e-6, 1e-3);
        expectInconsistentSpacing(smallA, smallB, "1e-3 vs 1e-3+1e-6");
    }

    private static void expectInconsistentSpacing(Zone first, Zone second, String label) {
        try {
            NavTerrain.fromZones(List.of(first, second));
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage() != null && expected.getMessage().contains("Inconsistent tile spacing"),
                    "unexpected error message for " + label + ": " + expected.getMessage());
            return;
        }
        throw new AssertionError("expected inconsistent spacing rejection for " + label);
    }

    private static Zone rectZone(String map, double x0, double z0, double x1, double z1) {
        return new Zone(map, List.of(
                new Vec(x0, DEPTH, z0),
                new Vec(x1, DEPTH, z0),
                new Vec(x1, DEPTH, z1),
                new Vec(x0, DEPTH, z1)),
                0.0, 1.2, 0.3);
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
