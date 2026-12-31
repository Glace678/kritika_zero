// 【模块职责】在固定地床上推进浅水深度和水平守恒动量。
// 【上游入口与下游输出】NavTerrain 构造格块，WaterInteraction 输入作用，房间读取场值。
// 【线程模型与不变量】块实例线程封闭；共享网格面的质量通量相反，水深与动量不可混加。
// 【安全修改指南（供人类与轻量 AI 阅读）】改 HLL 或时间步先复核静水平衡、守恒和薄水。

package org.jfzr.physics.fluid;

import java.util.Arrays;

/**
 * Closed rectangular finite-volume shallow-water patch. Units: metres and seconds; the conserved
 * momenta qx and qy are depth times velocity (m²/s). Bathymetry is fixed for the patch lifetime.
 * Hydrostatic reconstruction preserves resting lakes; HLL couples faces; SSP-RK2 advances time.
 * A single mass flux is applied with opposite signs to adjacent cells. Do not independently clip
 * positive depths or apply actor impulses as height additions. Instances are thread-confined.
 */
public final class ShallowWater {
    public static final double GRAVITY = 9.81;
    static final double DRY_TOLERANCE = 1e-10;
    static final double MIN_CELL_SPACING = 1e-3;
    // Symmetric HLL cancels a donor cell's two opposite velocity terms (see PROOF.md).
    private static final double SYMMETRIC_CFL = 0.45;
    private static final double ASYMMETRIC_CFL = 0.225;
    // Leave room for the wave speed to grow in the first SSP stage without a rejected step.
    private static final double PREDICTOR_MARGIN = 0.88;
    private static final int MAX_RETRIES = 64;
    private final int width;
    private final int height;
    private final double dx;
    private final double dy;
    private final double[] bed;
    private final boolean[] active;
    private final boolean symmetricHll;
    private State current;
    private final State intermediate;
    private State advanced;
    private final ShallowWaterFlux flux;

    static final class State {
        final double[] depth;
        final double[] qx;
        final double[] qy;

        State(int count) {
            depth = new double[count];
            qx = new double[count];
            qy = new double[count];
        }
    }

    public record Cell(double elevation, double depth, double qx, double qy) {
    }

    public record Gradient(double x, double y) {
    }

    public ShallowWater(int width, int height, double dx, double dy, double[] bed) {
        this(width, height, dx, dy, bed, null, true);
    }

    /** An inactive cell is an unknown or solid region, never an inferred area of open water. */
    public ShallowWater(int width, int height, double dx, double dy, double[] bed, boolean[] activeCells) {
        this(width, height, dx, dy, bed, activeCells, true);
    }

    public ShallowWater(int width, int height, double dx, double dy, double[] bed, boolean[] activeCells,
            boolean symmetricHll) {
        if (width < 1 || height < 1 || !isValidCellSpacing(dx, dy)
                || bed.length != Math.multiplyExact(width, height)) {
            throw new IllegalArgumentException("Invalid patch geometry");
        }
        this.width = width;
        this.height = height;
        this.dx = dx;
        this.dy = dy;
        this.bed = bed.clone();
        this.symmetricHll = symmetricHll;
        if (activeCells != null && activeCells.length != bed.length) {
            throw new IllegalArgumentException("Active-cell mask size mismatch");
        }
        active = activeCells == null ? null : activeCells.clone();
        for (double elevation : this.bed) {
            requireFinite(elevation);
        }
        current = new State(bed.length);
        intermediate = new State(bed.length);
        advanced = new State(bed.length);
        flux = new ShallowWaterFlux(width, height, this.bed, active, symmetricHll);
    }

    public void setCell(int x, int y, double depth, double qx, double qy) {
        int index = index(x, y);
        requireFinite(depth);
        requireFinite(qx);
        requireFinite(qy);
        if (!activeAt(index) && (depth != 0.0 || qx != 0.0 || qy != 0.0)) {
            throw new IllegalArgumentException("Inactive cell cannot contain water");
        }
        if (depth < 0.0 || (depth <= DRY_TOLERANCE && (qx != 0.0 || qy != 0.0))) {
            throw new IllegalArgumentException("Negative depth or nonzero momentum in a numerically dry cell");
        }
        requireAdmissibleDepth(index, depth);
        if (depth > DRY_TOLERANCE
                && (!Double.isFinite(qx / depth) || !Double.isFinite(qy / depth)
                        || !Double.isFinite(kinetic(depth, qx, qy)))) {
            throw new IllegalArgumentException("Extreme momentum in thin water cell");
        }
        current.depth[index] = depth;
        current.qx[index] = qx;
        current.qy[index] = qy;
    }

    public void initializeLake(double level) {
        requireFinite(level);
        for (int index = 0; index < bed.length; index++) {
            if (activeAt(index)) {
                double diff = level - bed[index];
                if (!Double.isFinite(diff)) {
                    throw new IllegalArgumentException("Nonfinite lake depth");
                }
                requireAdmissibleDepth(index, Math.max(0.0, diff));
            }
        }
        for (int index = 0; index < bed.length; index++) {
            current.depth[index] = activeAt(index) ? Math.max(0.0, level - bed[index]) : 0.0;
        }
        Arrays.fill(current.qx, 0.0);
        Arrays.fill(current.qy, 0.0);
    }

    public Cell cell(int x, int y) {
        int index = index(x, y);
        return new Cell(bed[index], current.depth[index], current.qx[index], current.qy[index]);
    }

    public boolean active(int x, int y) {
        return activeAt(index(x, y));
    }

    private boolean activeAt(int index) {
        return active == null || active[index];
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public double cellWidth() {
        return dx;
    }

    public double cellHeight() {
        return dy;
    }

    /** Advances exactly one accepted SSP-RK2 substep, returning its duration in seconds. */
    public double step(double upperBoundSeconds) {
        requireFinite(upperBoundSeconds);
        if (!(upperBoundSeconds > 0.0)) {
            throw new IllegalArgumentException("Positive time cap required");
        }
        double firstSpeed = flux.prepare(current);
        double dt = Math.min(upperBoundSeconds, PREDICTOR_MARGIN * stableStep(firstSpeed));
        for (int retry = 0; retry < MAX_RETRIES && dt > 0.0; retry++) {
            if (attemptStep(dt)) {
                State retired = current;
                current = advanced;
                advanced = retired;
                return dt;
            }
            dt *= 0.5;
            flux.prepare(current);
        }
        throw new ArithmeticException("Could not find an admissible SSP-RK2 step");
    }

    private boolean attemptStep(double dt) {
        if (!euler(current, intermediate, dt)) {
            return false;
        }
        double secondSpeed = flux.prepare(intermediate);
        if (dt > stableStep(secondSpeed) || !euler(intermediate, advanced, dt)) {
            return false;
        }
        for (int index = 0; index < bed.length; index++) {
            advanced.depth[index] = 0.5 * current.depth[index] + 0.5 * advanced.depth[index];
            advanced.qx[index] = 0.5 * current.qx[index] + 0.5 * advanced.qx[index];
            advanced.qy[index] = 0.5 * current.qy[index] + 0.5 * advanced.qy[index];
            regularizeDryMomentum(advanced, index);
        }
        return true;
    }

    private double stableStep(double speed) {
        if (speed == 0.0) {
            return Double.POSITIVE_INFINITY;
        }
        double cfl = symmetricHll ? SYMMETRIC_CFL : ASYMMETRIC_CFL;
        return cfl * Math.min(dx, dy) / speed;
    }

    private boolean euler(State input, State output, double dt) {
        copy(input, output);
        flux.sweep(input, output, true, dt / dx);
        flux.sweep(input, output, false, dt / dy);
        for (int index = 0; index < bed.length; index++) {
            if (!(output.depth[index] >= 0.0) || !Double.isFinite(output.depth[index])
                    || !Double.isFinite(output.qx[index]) || !Double.isFinite(output.qy[index])) {
                return false;
            }
            regularizeDryMomentum(output, index);
        }
        return true;
    }

    private void copy(State input, State output) {
        System.arraycopy(input.depth, 0, output.depth, 0, bed.length);
        System.arraycopy(input.qx, 0, output.qx, 0, bed.length);
        System.arraycopy(input.qy, 0, output.qy, 0, bed.length);
    }

    private static void regularizeDryMomentum(State state, int index) {
        if (state.depth[index] <= DRY_TOLERANCE) {
            state.qx[index] = 0.0;
            state.qy[index] = 0.0;
        }
    }

    /** Applies a horizontal momentum impulse per unit density (m⁴/s) and returns its kinetic work. */
    public double impulse(int x, int y, double impulseX, double impulseY) {
        requireFinite(impulseX);
        requireFinite(impulseY);
        int index = index(x, y);
        double depth = current.depth[index];
        if (depth <= DRY_TOLERANCE) {
            return 0.0;
        }
        double area = dx * dy;
        double nextX = current.qx[index] + impulseX / area;
        double nextY = current.qy[index] + impulseY / area;
        requireFinite(nextX);
        requireFinite(nextY);
        requireFinite(nextX / depth);
        requireFinite(nextY / depth);
        double before = kinetic(depth, current.qx[index], current.qy[index]);
        double after = kinetic(depth, nextX, nextY);
        requireFinite(after);
        double work = (after - before) * area;
        requireFinite(work);
        current.qx[index] = nextX;
        current.qy[index] = nextY;
        return work;
    }

    /** Nonnegative linear bottom drag, integrated exactly with depth held fixed. */
    public double dissipate(double dragPerSecond, double dt) {
        requireFinite(dragPerSecond);
        requireFinite(dt);
        if (dragPerSecond < 0.0 || dt < 0.0) {
            throw new IllegalArgumentException("Nonnegative drag and time required");
        }
        double factor = StrictMath.exp(-dragPerSecond * dt);
        if (factor == 1.0) {
            return 0.0;
        }
        double lossFraction = 1.0 - factor * factor;
        double lostEnergy = 0.0;
        for (int index = 0; index < bed.length; index++) {
            double cellKinetic = clampFinite(kinetic(current.depth[index], current.qx[index], current.qy[index]));
            lostEnergy = clampFinite(lostEnergy + cellKinetic * lossFraction);
            if (factor == 0.0) {
                current.qx[index] = 0.0;
                current.qy[index] = 0.0;
            } else {
                current.qx[index] *= factor;
                current.qy[index] *= factor;
            }
        }
        return clampFinite(lostEnergy * dx * dy);
    }

    public Gradient gradient(int x, int y) {
        index(x, y);
        int left = Math.max(0, x - 1);
        int right = Math.min(width - 1, x + 1);
        int bottom = Math.max(0, y - 1);
        int top = Math.min(height - 1, y + 1);
        double slopeX = 0.0;
        double slopeY = 0.0;
        if (!active(x, y)) {
            throw new IllegalArgumentException("A solid cell has no water normal");
        }
        if (!active(left, y)) {
            left = x;
        }
        if (!active(right, y)) {
            right = x;
        }
        if (!active(x, bottom)) {
            bottom = y;
        }
        if (!active(x, top)) {
            top = y;
        }
        if (right != left) {
            slopeX = (surfaceAt(right, y) - surfaceAt(left, y)) / ((right - left) * dx);
            if (!Double.isFinite(slopeX)) {
                slopeX = 0.0;
            }
        }
        if (top != bottom) {
            slopeY = (surfaceAt(x, top) - surfaceAt(x, bottom)) / ((top - bottom) * dy);
            if (!Double.isFinite(slopeY)) {
                slopeY = 0.0;
            }
        }
        return new Gradient(slopeX, slopeY);
    }

    private double surfaceAt(int x, int y) {
        int index = index(x, y);
        return bed[index] + current.depth[index];
    }

    public double volume() {
        double volume = 0.0;
        double error = 0.0;
        for (double depth : current.depth) {
            double increment = depth - error;
            double next = volume + increment;
            error = (next - volume) - increment;
            volume = next;
        }
        return volume * dx * dy;
    }

    /** Mechanical energy per unit density relative to a user-selected flat reference elevation. */
    public double energy(double datum) {
        requireFinite(datum);
        double energy = 0.0;
        for (int index = 0; index < bed.length; index++) {
            double depth = current.depth[index];
            double cellKinetic = clampFinite(kinetic(depth, current.qx[index], current.qy[index]));
            double potential = clampFinite(GRAVITY * depth * (0.5 * depth + (bed[index] - datum)));
            energy = clampFinite(energy + clampFinite(cellKinetic + potential));
        }
        return clampFinite(energy * dx * dy);
    }

    private static double kinetic(double depth, double qx, double qy) {
        if (depth <= DRY_TOLERANCE) {
            return 0.0;
        }
        double vx = qx / depth;
        double vy = qy / depth;
        return (0.5 * qx) * vx + (0.5 * qy) * vy;
    }

    private static double clampFinite(double value) {
        if (Double.isFinite(value)) {
            return value;
        }
        return value < 0.0 ? -Double.MAX_VALUE : Double.MAX_VALUE;
    }

    private int index(int x, int y) {
        if (x < 0 || x >= width || y < 0 || y >= height) {
            throw new IndexOutOfBoundsException("Point outside the water patch");
        }
        return y * width + x;
    }

    static boolean isValidCellSpacing(double dx, double dy) {
        if (!Double.isFinite(dx) || !Double.isFinite(dy)
                || !(dx >= MIN_CELL_SPACING) || !(dy >= MIN_CELL_SPACING)) {
            return false;
        }
        double area = dx * dy;
        return Double.isFinite(area) && area > 0.0;
    }

    private void requireAdmissibleDepth(int index, double depth) {
        if (!Double.isFinite(depth)
                || !Double.isFinite(bed[index] + depth)
                || !Double.isFinite(GRAVITY * depth)
                || !Double.isFinite((0.5 * GRAVITY) * depth * depth)) {
            throw new IllegalArgumentException("Extreme depth or hydrostatic pressure overflow");
        }
    }

    private static void requireFinite(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("Nonfinite fluid input");
        }
    }
}
