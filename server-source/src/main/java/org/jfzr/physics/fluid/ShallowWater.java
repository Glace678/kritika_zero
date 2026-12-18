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
    private static final double DRY_TOLERANCE = 1e-10;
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
    private final int[] sparseCells;
    private final int[] sparseXFaces;
    private final int[] sparseYFaces;
    private final boolean symmetricHll;
    private State current;
    private final State intermediate;
    private State advanced;
    private final double[] surface;
    private final double[] baseWave;
    private final double[] signalX;
    private final double[] signalY;
    private final double[] velocityX;
    private final double[] velocityY;

    private static final class State {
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
        if (width < 1 || height < 1 || !Double.isFinite(dx) || !Double.isFinite(dy)
                || !(dx > 0.0) || !(dy > 0.0) || bed.length != Math.multiplyExact(width, height)) {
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
        if (activeCells == null) {
            active = null;
        } else {
            active = activeCells.clone();
        }
        boolean sparse = sparseMask(active);
        if (sparse) {
            sparseCells = activeCellsInOrder();
            sparseXFaces = sparseFaces(1, height, width - 1);
            sparseYFaces = sparseFaces(width, height - 1, width);
        } else {
            sparseCells = null;
            sparseXFaces = null;
            sparseYFaces = null;
        }
        for (double elevation : this.bed) {
            requireFinite(elevation);
        }
        current = new State(bed.length);
        intermediate = new State(bed.length);
        advanced = new State(bed.length);
        surface = new double[bed.length];
        baseWave = new double[bed.length];
        velocityX = new double[bed.length];
        signalX = new double[bed.length];
        signalY = new double[bed.length];
        velocityY = new double[bed.length];
    }

    private static boolean sparseMask(boolean[] mask) {
        if (mask == null) {
            return false;
        }
        int wettable = 0;
        for (boolean usable : mask) {
            if (usable && ++wettable > mask.length / 4) {
                return false;
            }
        }
        return true;
    }

    private int[] activeCellsInOrder() {
        int[] cells = new int[active.length / 4];
        int count = 0;
        for (int index = 0; index < active.length; index++) {
            if (active[index]) {
                cells[count++] = index;
            }
        }
        return Arrays.copyOf(cells, count);
    }

    private int[] sparseFaces(int stride, int rows, int columns) {
        // Preserve the dense traversal order and all active/solid wall faces.
        int[] faces = new int[bed.length];
        int count = 0;
        for (int row = 0; row < rows; row++) {
            int start = row * width;
            for (int left = start; left < start + columns; left++) {
                if (active[left] || active[left + stride]) {
                    faces[count++] = left;
                }
            }
        }
        return Arrays.copyOf(faces, count);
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
        current.depth[index] = depth;
        current.qx[index] = qx;
        current.qy[index] = qy;
    }

    public void initializeLake(double level) {
        requireFinite(level);
        for (int index = 0; index < bed.length; index++) {
            current.depth[index] = 0.0;
            if (activeAt(index)) {
                current.depth[index] = Math.max(0.0, level - bed[index]);
            }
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
        double firstSpeed = prepare(current);
        double dt = Math.min(upperBoundSeconds, PREDICTOR_MARGIN * stableStep(firstSpeed));
        for (int retry = 0; retry < MAX_RETRIES && dt > 0.0; retry++) {
            if (attemptStep(dt)) {
                State retired = current;
                current = advanced;
                advanced = retired;
                return dt;
            }
            dt *= 0.5;
            prepare(current);
        }
        throw new ArithmeticException("Could not find an admissible SSP-RK2 step");
    }

    private boolean attemptStep(double dt) {
        if (!euler(current, intermediate, dt)) {
            return false;
        }
        double secondSpeed = prepare(intermediate);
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
        double cfl = ASYMMETRIC_CFL;
        if (symmetricHll) {
            cfl = SYMMETRIC_CFL;
        }
        return cfl * Math.min(dx, dy) / speed;
    }

    private double prepare(State state) {
        double maxSpeed = 0.0;
        if (sparseCells != null) {
            // Fixed solids never enter reconstruction. Their wall velocities remain zero.
            for (int index : sparseCells) {
                maxSpeed = Math.max(maxSpeed, prepareCell(state, index));
            }
            return maxSpeed;
        }
        for (int index = 0; index < bed.length; index++) {
            maxSpeed = Math.max(maxSpeed, prepareCell(state, index));
        }
        return maxSpeed;
    }

    private double prepareCell(State state, int index) {
        double depth = state.depth[index];
        surface[index] = depth + bed[index];
        velocityX[index] = 0.0;
        velocityY[index] = 0.0;
        if (depth > DRY_TOLERANCE) {
            velocityX[index] = state.qx[index] / depth;
            velocityY[index] = state.qy[index] / depth;
        }
        double wave = Math.sqrt(GRAVITY * depth);
        baseWave[index] = wave;
        signalX[index] = Math.abs(velocityX[index]) + wave;
        signalY[index] = Math.abs(velocityY[index]) + wave;
        return Math.max(signalX[index], signalY[index]);
    }

    private boolean euler(State input, State output, double dt) {
        copy(input, output);
        sweep(input, output, true, dt / dx);
        sweep(input, output, false, dt / dy);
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

    private void sweep(State input, State output, boolean alongX, double dtOverSpacing) {
        int stride = width;
        int rowCount = height - 1;
        int columnCount = width;
        double[] boundedSignal = signalY;
        double[] normalVelocity = velocityY;
        double[] tangentVelocity = velocityX;
        double[] normalMomentum = output.qy;
        double[] tangentMomentum = output.qx;
        int[] sparseFaces = sparseYFaces;
        if (alongX) {
            stride = 1;
            rowCount = height;
            columnCount = width - 1;
            boundedSignal = signalX;
            normalVelocity = velocityX;
            tangentVelocity = velocityY;
            normalMomentum = output.qx;
            tangentMomentum = output.qy;
            sparseFaces = sparseXFaces;
        }
        if (sparseFaces == null) {
            sweepInterior(input, output, stride, rowCount, columnCount, dtOverSpacing,
                    normalVelocity, tangentVelocity, normalMomentum, tangentMomentum, boundedSignal);
        } else {
            sweepSparse(input, output, sparseFaces, stride, dtOverSpacing,
                    normalVelocity, tangentVelocity, normalMomentum, tangentMomentum, boundedSignal);
        }
        updateWalls(input, normalVelocity, normalMomentum, stride, alongX, dtOverSpacing);
    }

    private void sweepInterior(State input, State output, int stride, int rowCount, int columnCount,
            double scale, double[] normalVelocity, double[] tangentVelocity, double[] normalMomentum,
            double[] tangentMomentum, double[] boundedSignal) {
        for (int row = 0; row < rowCount; row++) {
            int start = row * width;
            for (int left = start; left < start + columnCount; left++) {
                int right = left + stride;
                if (active == null || (active[left] && active[right])) {
                    updateFace(input, output, left, right, scale, normalVelocity, tangentVelocity,
                            normalMomentum, tangentMomentum, boundedSignal);
                } else {
                    updateMaskWall(input, left, right, scale, normalVelocity, normalMomentum);
                }
            }
        }
    }

    private void sweepSparse(State input, State output, int[] faces, int stride, double scale,
            double[] normalVelocity, double[] tangentVelocity, double[] normalMomentum,
            double[] tangentMomentum, double[] boundedSignal) {
        for (int left : faces) {
            int right = left + stride;
            if (active[left] && active[right]) {
                updateFace(input, output, left, right, scale, normalVelocity, tangentVelocity,
                        normalMomentum, tangentMomentum, boundedSignal);
            } else {
                updateMaskWall(input, left, right, scale, normalVelocity, normalMomentum);
            }
        }
    }

    private void updateMaskWall(State input, int left, int right, double scale, double[] velocity,
            double[] momentum) {
        if (active[left]) {
            momentum[left] -= wallPressure(input.depth[left], velocity[left], scale);
        }
        if (active[right]) {
            momentum[right] += wallPressure(input.depth[right], -velocity[right], scale);
        }
    }

    private void updateFace(State input, State output, int left, int right, double scale,
            double[] normalVelocity, double[] tangentVelocity, double[] normalMomentum, double[] tangentMomentum,
            double[] boundedSignal) {
        double leftDepth = input.depth[left];
        double rightDepth = input.depth[right];
        if (bed[left] < bed[right]) {
            leftDepth = Math.max(0.0, surface[left] - bed[right]);
        } else if (bed[right] < bed[left]) {
            rightDepth = Math.max(0.0, surface[right] - bed[left]);
        }
        double leftNormal = normalVelocity[left];
        double rightNormal = normalVelocity[right];

        // The exact resting-lake shortcut also covers pairs of completely dry cells.
        if (leftDepth == rightDepth && leftNormal == 0.0 && rightNormal == 0.0
                && (leftDepth == 0.0 || tangentVelocity[left] == tangentVelocity[right])) {
            return;
        }

        // Truncating a column can only lower its wave speed. Both brackets enclose its characteristics.
        if (symmetricHll) {
            double signal = Math.max(boundedSignal[left], boundedSignal[right]);
            double halfScale = 0.5 * scale;
            applyDonors(output, left, right, normalMomentum, tangentMomentum, tangentVelocity,
                    leftDepth, rightDepth, leftNormal, rightNormal, halfScale, halfScale, -signal, signal);
        } else {
            applyAsymmetricHll(output, left, right, scale, normalMomentum, tangentMomentum, tangentVelocity,
                    leftDepth, rightDepth, baseWave[left], baseWave[right], leftNormal, rightNormal);
        }
    }

    private void applyAsymmetricHll(State output, int left, int right, double scale, double[] normalMomentum,
            double[] tangentMomentum, double[] tangentVelocity, double leftDepth, double rightDepth,
            double leftWave, double rightWave, double leftNormal, double rightNormal) {
        double lowerSpeed = Math.min(0.0, Math.min(leftNormal - leftWave, rightNormal - rightWave));
        double upperSpeed = Math.max(0.0, Math.max(leftNormal + leftWave, rightNormal + rightWave));
        double speedWidth = upperSpeed - lowerSpeed;
        if (!(speedWidth > 0.0)) {
            return;
        }

        // Factor HLL into two donor weights shared by all transported quantities.
        double speedFactor = scale / speedWidth;
        double leftWeight = upperSpeed * speedFactor;
        double rightWeight = -lowerSpeed * speedFactor;
        applyDonors(output, left, right, normalMomentum, tangentMomentum, tangentVelocity, leftDepth,
                rightDepth, leftNormal, rightNormal, leftWeight, rightWeight, lowerSpeed, upperSpeed);
    }

    private void applyDonors(State output, int left, int right, double[] normalMomentum, double[] tangentMomentum,
            double[] tangentVelocity, double leftDepth, double rightDepth, double leftNormal, double rightNormal,
            double leftWeight, double rightWeight, double lowerSpeed, double upperSpeed) {
        double leftMass = leftWeight * (leftNormal - lowerSpeed) * leftDepth;
        double rightMass = rightWeight * (rightNormal - upperSpeed) * rightDepth;
        double mass = leftMass + rightMass;
        output.depth[left] -= mass;
        output.depth[right] += mass;
        double normalTransport = leftMass * leftNormal + rightMass * rightNormal;

        // Subtract each side's own reconstructed pressure before differencing; this is its bed source.
        double pressureJump = (0.5 * GRAVITY) * (rightDepth - leftDepth) * (rightDepth + leftDepth);
        normalMomentum[left] -= normalTransport + rightWeight * pressureJump;
        normalMomentum[right] += normalTransport - leftWeight * pressureJump;
        double tangentTransport = leftMass * tangentVelocity[left] + rightMass * tangentVelocity[right];
        tangentMomentum[left] -= tangentTransport;
        tangentMomentum[right] += tangentTransport;
    }

    private void updateWalls(State input, double[] velocity, double[] momentum, int stride,
            boolean alongX, double scale) {
        int count = width;
        int firstStride = 1;
        int distance = (height - 1) * stride;
        if (alongX) {
            count = height;
            firstStride = width;
            distance = width - 1;
        }
        for (int boundary = 0; boundary < count; boundary++) {
            int first = boundary * firstStride;
            int last = first + distance;
            // Mirrored ghost states exchange normal momentum, but pass zero mass or tangential momentum.
            momentum[first] += wallPressure(input.depth[first], -velocity[first], scale);
            momentum[last] -= wallPressure(input.depth[last], velocity[last], scale);
        }
    }

    private static double wallPressure(double depth, double outwardVelocity, double scale) {
        if (outwardVelocity == 0.0) {
            return 0.0;
        }
        double waveSpeed = Math.abs(outwardVelocity) + Math.sqrt(GRAVITY * depth);
        return scale * depth * outwardVelocity * (outwardVelocity + waveSpeed);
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
        if (current.depth[index] <= DRY_TOLERANCE) {
            return 0.0;
        }
        double area = dx * dy;
        double nextX = current.qx[index] + impulseX / area;
        double nextY = current.qy[index] + impulseY / area;
        requireFinite(nextX);
        requireFinite(nextY);
        double before = kinetic(current.depth[index], current.qx[index], current.qy[index]);
        double after = kinetic(current.depth[index], nextX, nextY);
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
        double lostEnergy = 0.0;
        for (int index = 0; index < bed.length; index++) {
            double kinetic = kinetic(current.depth[index], current.qx[index], current.qy[index]);
            lostEnergy += kinetic * (1.0 - factor * factor);
            current.qx[index] *= factor;
            current.qy[index] *= factor;
        }
        return lostEnergy * dx * dy;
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
        }
        if (top != bottom) {
            slopeY = (surfaceAt(x, top) - surfaceAt(x, bottom)) / ((top - bottom) * dy);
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
            double potential = GRAVITY * depth * (0.5 * depth + (bed[index] - datum));
            energy += kinetic(depth, current.qx[index], current.qy[index]) + potential;
        }
        return energy * dx * dy;
    }

    private static double kinetic(double depth, double qx, double qy) {
        if (depth <= DRY_TOLERANCE) {
            return 0.0;
        }
        return 0.5 * (qx * qx + qy * qy) / depth;
    }

    private int index(int x, int y) {
        if (x < 0 || x >= width || y < 0 || y >= height) {
            throw new IndexOutOfBoundsException("Point outside the water patch");
        }
        return y * width + x;
    }

    private static void requireFinite(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("Nonfinite fluid input");
        }
    }
}
