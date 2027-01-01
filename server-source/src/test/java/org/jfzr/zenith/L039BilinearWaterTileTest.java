package org.jfzr.zenith;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.List;
import java.util.TreeSet;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.navigation.BilinearWaterTile;
import org.jfzr.physics.navigation.BilinearWaterTile.DepthBounds;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;

/**
 * Adversarial regression tests for BilinearWaterTile.roundOut finiteness and
 * BilinearWaterTile.axis overflow-free, strictly monotonic subdivision.
 */
public final class L039BilinearWaterTileTest {
    private L039BilinearWaterTileTest() {
    }

    public static void main(String[] args) throws Exception {
        verifyHugeSpanSubdivisionP21A();
        verifyNarrowTileSubdivisionP21B();
        verifyMaxValueDepthBoundsAndSubdivisionP21C();
        verifyNegativeCoordinateSamplingAccuracy();
        verifyRoundOutRejectsNonFiniteAdjustment();
        System.out.println("L039BilinearWaterTileTest passed");
    }

    private static void verifyHugeSpanSubdivisionP21A() {
        double min = -1e308;
        double max = 1e308;
        BilinearWaterTile tile = new BilinearWaterTile(zone(min, min, max, max, 0.2, 0.4, 0.8, 0.6));
        List<Cell> cells2 = tile.subdivide(2);
        require(cells2.size() == 4, "Expected 4 subcells for subdivide(2) on [-1e308, 1e308]");
        for (Cell cell : cells2) {
            double x0 = cell.tile().minimum().x();
            double x1 = cell.tile().maximum().x();
            double z0 = cell.tile().minimum().y();
            double z1 = cell.tile().maximum().y();
            require(Double.isFinite(x0) && Double.isFinite(x1) && x0 < x1, "Subcell X bounds must be finite and positive");
            require(Double.isFinite(z0) && Double.isFinite(z1) && z0 < z1, "Subcell Z bounds must be finite and positive");
            require(Double.isFinite(cell.surface().depth()), "Subcell depth must be finite");
        }
        require(cells2.get(0).tile().maximum().x() == 0.0, "Midpoint of [-1e308, 1e308] should be 0.0");
        require(cells2.get(0).tile().maximum().y() == 0.0, "Midpoint Z of [-1e308, 1e308] should be 0.0");

        List<Cell> cells3 = tile.subdivide(3);
        require(cells3.size() == 9, "Expected 9 subcells for subdivide(3) on [-1e308, 1e308]");
    }

    private static void verifyNarrowTileSubdivisionP21B() {
        double x0 = 1.0;
        double x1 = Math.nextUp(x0);
        BilinearWaterTile narrowX = new BilinearWaterTile(zone(x0, 0.0, x1, 1.0, 0.1, 0.2, 0.3, 0.4));
        List<Cell> single = narrowX.subdivide(1);
        require(single.size() == 1, "subdivide(1) must succeed on a 1-ULP narrow tile");
        require(single.getFirst().tile().minimum().x() == x0 && single.getFirst().tile().maximum().x() == x1,
            "subdivide(1) must preserve exact 1-ULP tile bounds");
        verifyDegradedSubdivision(narrowX.subdivide(2), 2, x0, 0.0, x1, 1.0,
            "1-ULP narrow X tile subdivide(2)");

        BilinearWaterTile narrowZ = new BilinearWaterTile(zone(0.0, x0, 1.0, x1, 0.1, 0.2, 0.3, 0.4));
        require(narrowZ.subdivide(1).size() == 1, "subdivide(1) must succeed on a 1-ULP narrow Z tile");
        verifyDegradedSubdivision(narrowZ.subdivide(2), 2, 0.0, x0, 1.0, x1,
            "1-ULP narrow Z tile subdivide(2)");

        BilinearWaterTile subnormal = new BilinearWaterTile(zone(0.0, 0.0, Double.MIN_VALUE, 1.0, 0.1, 0.1, 0.1, 0.1));
        require(subnormal.subdivide(1).size() == 1, "subdivide(1) must succeed on a subnormal narrow tile");
        verifyDegradedSubdivision(subnormal.subdivide(2), 2, 0.0, 0.0, Double.MIN_VALUE, 1.0,
            "Subnormal 1-ULP tile subdivide(2)");

        double x2 = Math.nextUp(x1);
        BilinearWaterTile twoUlp = new BilinearWaterTile(zone(x0, 0.0, x2, 1.0, 0.1, 0.2, 0.3, 0.4));
        require(twoUlp.subdivide(2).size() == 4, "2-ULP tile must allow subdivide(2)");
        verifyDegradedSubdivision(twoUlp.subdivide(3), 6, x0, 0.0, x2, 1.0,
            "2-ULP narrow X tile subdivide(3)");
    }

    private static void verifyDegradedSubdivision(List<Cell> cells, int expectedSize,
                                                  double minX, double minZ, double maxX, double maxZ,
                                                  String label) {
        require(cells.size() == expectedSize,
            label + " must degrade to " + expectedSize + " positive-area subcells, got " + cells.size());
        TreeSet<Double> xs = new TreeSet<>();
        TreeSet<Double> zs = new TreeSet<>();
        long negZeroBits = Double.doubleToRawLongBits(-0.0);
        for (Cell cell : cells) {
            Tile tile = cell.tile();
            double cx0 = tile.minimum().x();
            double cx1 = tile.maximum().x();
            double cz0 = tile.minimum().y();
            double cz1 = tile.maximum().y();
            require(Double.isFinite(cx0) && Double.isFinite(cx1) && cx0 < cx1,
                label + " X bounds must be finite and positive");
            require(Double.isFinite(cz0) && Double.isFinite(cz1) && cz0 < cz1,
                label + " Z bounds must be finite and positive");
            require(Double.doubleToRawLongBits(cx0) != negZeroBits
                    && Double.doubleToRawLongBits(cx1) != negZeroBits
                    && Double.doubleToRawLongBits(cz0) != negZeroBits
                    && Double.doubleToRawLongBits(cz1) != negZeroBits,
                label + " coordinates must not contain -0.0");
            require(Double.isFinite(cell.surface().depth()), label + " depth must be finite");
            xs.add(cx0);
            xs.add(cx1);
            zs.add(cz0);
            zs.add(cz1);
        }
        require(xs.first() == minX && xs.last() == maxX, label + " must cover exact [minX, maxX]");
        require(zs.first() == minZ && zs.last() == maxZ, label + " must cover exact [minZ, maxZ]");
        require(cells.size() == (xs.size() - 1) * (zs.size() - 1),
            label + " must form a complete conforming grid");
        TerrainNavigation nav = TerrainNavigation.fromCells(cells);
        require(nav.mesh().triangles().size() == cells.size() * 2,
            label + " must build a valid navigation mesh");
    }

    private static void verifyMaxValueDepthBoundsAndSubdivisionP21C() {
        BilinearWaterTile uniformMax = new BilinearWaterTile(
            zone(0.0, 0.0, 3.0, 3.0, Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE));
        DepthBounds bounds = uniformMax.depthAt(new Point2(1.0, 1.0));
        require(Double.isFinite(bounds.lower()) && Double.isFinite(bounds.upper()),
            "DepthBounds at (1,1) for Double.MAX_VALUE 3x3 tile must be finite");
        require(bounds.lower() <= Double.MAX_VALUE && bounds.upper() <= Double.MAX_VALUE,
            "DepthBounds must not exceed Double.MAX_VALUE");
        require(bounds.lower() == Double.MAX_VALUE && bounds.upper() == Double.MAX_VALUE,
            "Uniform Double.MAX_VALUE tile must preserve exact corner depth");

        List<Cell> cells = uniformMax.subdivide(3);
        require(cells.size() == 9, "subdivide(3) on Double.MAX_VALUE 3x3 tile must produce 9 cells");
        for (Cell cell : cells) {
            require(Double.isFinite(cell.surface().depth()) && cell.surface().depth() <= Double.MAX_VALUE,
                "Subcell depth must be finite and <= Double.MAX_VALUE");
        }

        BilinearWaterTile mixedMax = new BilinearWaterTile(
            zone(0.0, 0.0, 3.0, 3.0, 0.0, Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE));
        DepthBounds mixed = mixedMax.depthAt(new Point2(1.0, 1.0));
        require(Double.isFinite(mixed.lower()) && Double.isFinite(mixed.upper()),
            "Mixed Double.MAX_VALUE depth bounds must be finite");
        require(mixed.lower() >= 0.0 && mixed.lower() <= mixed.upper() && mixed.upper() <= Double.MAX_VALUE,
            "Mixed Double.MAX_VALUE depth bounds must stay within corner extrema");
        require(mixedMax.subdivide(3).size() == 9, "subdivide(3) on mixed Double.MAX_VALUE tile must succeed");
    }

    private static void verifyNegativeCoordinateSamplingAccuracy() {
        double d0 = 0.1;
        double d1 = 0.4;
        double d2 = 0.9;
        double d3 = 0.2;
        BilinearWaterTile tile = new BilinearWaterTile(zone(-10.0, -20.0, -7.0, -17.0, d0, d1, d2, d3));
        double[][] samples = {
            {-10.0, -20.0}, {-7.0, -17.0}, {-9.0, -19.0}, {-8.0, -18.0}, {-8.5, -18.5}
        };
        BigDecimal minCorner = new BigDecimal(d0);
        BigDecimal maxCorner = new BigDecimal(d2);
        for (double[] sample : samples) {
            DepthBounds bounds = tile.depthAt(new Point2(sample[0], sample[1]));
            BigDecimal lower = new BigDecimal(bounds.lower());
            BigDecimal upper = new BigDecimal(bounds.upper());
            BigDecimal exactNumerator = exactNumerator(-10.0, -20.0, -7.0, -17.0, d0, d1, d2, d3, sample[0], sample[1]);
            BigDecimal denominator = BigDecimal.valueOf(9);
            require(lower.compareTo(minCorner) >= 0 && upper.compareTo(maxCorner) <= 0,
                "Bounds must stay within [minCorner, maxCorner]");
            require(lower.multiply(denominator).compareTo(exactNumerator) <= 0,
                "Lower bound must not exceed exact bilinear depth");
            require(upper.multiply(denominator).compareTo(exactNumerator) >= 0,
                "Upper bound must not fall below exact bilinear depth");
        }
        List<Cell> cells = tile.subdivide(3);
        require(cells.size() == 9, "Negative-coordinate subdivide(3) must produce 9 cells");
        TerrainNavigation nav = TerrainNavigation.fromCells(cells);
        require(nav.mesh().triangles().size() == 18, "Conforming 3x3 negative-coordinate grid must yield 18 triangles");
    }

    private static void verifyRoundOutRejectsNonFiniteAdjustment() throws Exception {
        Method roundOut = BilinearWaterTile.class.getDeclaredMethod("roundOut", BigDecimal.class, boolean.class);
        roundOut.setAccessible(true);
        BigDecimal aboveMax = new BigDecimal(Double.MAX_VALUE).add(BigDecimal.ONE);
        BigDecimal belowMin = new BigDecimal(-Double.MAX_VALUE).subtract(BigDecimal.ONE);
        rejectInvocationIllegalArgument(() -> roundOut.invoke(null, aboveMax, true),
            "roundOut must reject upward adjustment overflowing to +Infinity");
        rejectInvocationIllegalArgument(() -> roundOut.invoke(null, belowMin, false),
            "roundOut must reject downward adjustment overflowing to -Infinity");
    }

    private static BigDecimal exactNumerator(double minX, double minZ, double maxX, double maxZ,
                                             double d0, double d1, double d2, double d3, double x, double z) {
        BigDecimal bx = new BigDecimal(x);
        BigDecimal bz = new BigDecimal(z);
        BigDecimal west = new BigDecimal(maxX).subtract(bx);
        BigDecimal east = bx.subtract(new BigDecimal(minX));
        BigDecimal south = new BigDecimal(maxZ).subtract(bz);
        BigDecimal north = bz.subtract(new BigDecimal(minZ));
        BigDecimal southern = west.multiply(new BigDecimal(d0)).add(east.multiply(new BigDecimal(d1)));
        BigDecimal northern = west.multiply(new BigDecimal(d3)).add(east.multiply(new BigDecimal(d2)));
        return south.multiply(southern).add(north.multiply(northern));
    }

    private static Zone zone(double minX, double minZ, double maxX, double maxZ,
                             double sw, double se, double ne, double nw) {
        List<Vec> corners = List.of(
            new Vec(minX, sw, minZ),
            new Vec(maxX, se, minZ),
            new Vec(maxX, ne, maxZ),
            new Vec(minX, nw, maxZ));
        return new Zone("test-map", corners, 0.0, 1.0, 0.5);
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void run() throws Exception;
    }

    private static void rejectInvocationIllegalArgument(ThrowingCall operation, String message) throws Exception {
        try {
            operation.run();
        } catch (InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof IllegalArgumentException) {
                return;
            }
            throw wrapped;
        }
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
