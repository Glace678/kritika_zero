// 【模块职责】在单个格内界定双线性地床与水深范围。
// 【上游入口与下游输出】TerrainNavigation 使用已知 Zone 和实际世界坐标进行细化。
// 【线程模型与不变量】四角给出极值，深度边界向外舍入，不推断邻格。
// 【安全修改指南（供人类与轻量 AI 阅读）】改采样先用格边与极值回归验证保守性。

package org.jfzr.physics.navigation;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/**
 * Refines one observed axis-aligned terrain cell without guessing neighboring land.
 * A bilinear surface on a rectangle has extrema at corners. The exposed subcell
 * depths are strictly outward rounded at their actual world coordinates.
 */
public final class BilinearWaterTile {
    private static final MathContext BELOW = new MathContext(50, RoundingMode.FLOOR);
    private static final MathContext ABOVE = new MathContext(50, RoundingMode.CEILING);
    private static final MathContext AXIS = new MathContext(50, RoundingMode.HALF_EVEN);
    private final Tile bounds;
    private final List<BigDecimal> depths;
    private final BigDecimal minDepth;
    private final BigDecimal maxDepth;
    private final BigDecimal minX;
    private final BigDecimal minZ;
    private final BigDecimal maxX;
    private final BigDecimal maxZ;
    private final BigDecimal denominator;
    private final double limit;
    private final double drag;

    public BilinearWaterTile(Zone zone) {
        List<Vec> vertices = zone.vertices();
        if (vertices.size() != 4) {
            throw new IllegalArgumentException("Bilinear interpolation requires a four-corner tile");
        }
        bounds = new Tile(horizontal(vertices.getFirst()), horizontal(vertices.get(2)));
        if (!horizontal(vertices.get(1)).equals(bounds.southeast())
            || !horizontal(vertices.getLast()).equals(bounds.northwest())) {
            throw new IllegalArgumentException("Bilinear interpolation requires SW, SE, NE, NW corners");
        }
        depths = vertices.stream().map(vertex -> new BigDecimal(vertex.y())).toList();
        minDepth = depths.stream().min(BigDecimal::compareTo).orElseThrow();
        maxDepth = depths.stream().max(BigDecimal::compareTo).orElseThrow();
        minX = new BigDecimal(bounds.minimum().x());
        minZ = new BigDecimal(bounds.minimum().y());
        maxX = new BigDecimal(bounds.maximum().x());
        maxZ = new BigDecimal(bounds.maximum().y());
        denominator = maxX.subtract(minX).multiply(maxZ.subtract(minZ));
        limit = zone.limit();
        drag = zone.drag();
    }

    private static Point2 horizontal(Vec world) {
        return new Point2(world.x(), world.z());
    }

    public record DepthBounds(double lower, double upper) {
        public DepthBounds {
            if (!Double.isFinite(lower) || !Double.isFinite(upper) || lower > upper) {
                throw new IllegalArgumentException("Depth bounds must be finite and ordered");
            }
        }
    }

    public Tile bounds() {
        return bounds;
    }

    public double limit() {
        return limit;
    }

    public DepthBounds depthAt(Point2 world) {
        BigDecimal numerator = depthNumerator(world);
        BigDecimal below = numerator.divide(denominator, BELOW).max(minDepth);
        BigDecimal above = numerator.divide(denominator, ABOVE).min(maxDepth);
        return new DepthBounds(roundOut(below, false), roundOut(above, true));
    }

    private BigDecimal depthNumerator(Point2 world) {
        BigDecimal x = new BigDecimal(world.x());
        BigDecimal z = new BigDecimal(world.y());
        if (x.compareTo(minX) < 0 || x.compareTo(maxX) > 0 || z.compareTo(minZ) < 0 || z.compareTo(maxZ) > 0) {
            throw new IllegalArgumentException("Interpolation outside observed water tile");
        }
        BigDecimal west = maxX.subtract(x);
        BigDecimal east = x.subtract(minX);
        BigDecimal south = maxZ.subtract(z);
        BigDecimal north = z.subtract(minZ);
        BigDecimal southern = west.multiply(depths.get(0)).add(east.multiply(depths.get(1)));
        BigDecimal northern = west.multiply(depths.get(3)).add(east.multiply(depths.get(2)));
        return south.multiply(southern).add(north.multiply(northern));
    }

    private static double roundOut(BigDecimal value, boolean upward) {
        double rounded = value.doubleValue();
        if (!Double.isFinite(rounded)) {
            throw new IllegalArgumentException("Modeled depth is outside finite binary64 range");
        }
        int direction = new BigDecimal(rounded).compareTo(value);
        double adjusted = rounded;
        if (upward && direction < 0) {
            adjusted = Math.nextUp(rounded);
        } else if (!upward && direction > 0) {
            adjusted = Math.nextDown(rounded);
        }
        if (!Double.isFinite(adjusted)) {
            throw new IllegalArgumentException("Modeled depth is outside finite binary64 range");
        }
        return adjusted;
    }

    public List<Cell> subdivide(int divisions) {
        if (divisions < 1 || divisions > 64) {
            throw new IllegalArgumentException("Use one through 64 conforming subdivisions per axis");
        }
        double[] axisX = axis(bounds.minimum().x(), bounds.maximum().x(), divisions);
        double[] axisZ = axis(bounds.minimum().y(), bounds.maximum().y(), divisions);
        double[][] depth = sampleGrid(axisX, axisZ);
        List<Cell> cells = new ArrayList<>(divisions * divisions);
        for (int z = 0; z < divisions; z++) {
            for (int x = 0; x < divisions; x++) {
                Tile subcell = new Tile(new Point2(axisX[x], axisZ[z]), new Point2(axisX[x + 1], axisZ[z + 1]));
                double upper = maxCorners(depth, x, z);
                cells.add(new Cell(subcell, new Surface(upper, drag, limit)));
            }
        }
        return List.copyOf(cells);
    }

    private static double[] axis(double minimum, double maximum, int divisions) {
        double[] coordinates = new double[divisions + 1];
        coordinates[0] = minimum;
        BigDecimal min = new BigDecimal(minimum);
        BigDecimal max = new BigDecimal(maximum);
        BigDecimal divisor = BigDecimal.valueOf(divisions);
        for (int index = 1; index < divisions; index++) {
            BigDecimal weighted = min.multiply(BigDecimal.valueOf(divisions - index))
                .add(max.multiply(BigDecimal.valueOf(index)));
            double coordinate = weighted.divide(divisor, AXIS).doubleValue();
            if (!Double.isFinite(coordinate)) {
                throw new IllegalArgumentException("Subdivision coordinate is outside finite binary64 range");
            }
            coordinates[index] = coordinate;
        }
        coordinates[divisions] = maximum;
        for (int index = 0; index < divisions; index++) {
            if (!(coordinates[index] < coordinates[index + 1])) {
                throw new IllegalArgumentException(
                    "Subdivision granularity exceeds binary64 precision for axis [" + minimum + ", " + maximum + "]");
            }
        }
        return coordinates;
    }

    private double[][] sampleGrid(double[] axisX, double[] axisZ) {
        double[][] depth = new double[axisZ.length][axisX.length];
        for (int z = 0; z < axisZ.length; z++) {
            for (int x = 0; x < axisX.length; x++) {
                depth[z][x] = depthAt(new Point2(axisX[x], axisZ[z])).upper;
            }
        }
        return depth;
    }

    private static double maxCorners(double[][] depth, int x, int z) {
        double south = Math.max(depth[z][x], depth[z][x + 1]);
        double north = Math.max(depth[z + 1][x], depth[z + 1][x + 1]);
        return Math.max(0, Math.max(south, north));
    }
}
