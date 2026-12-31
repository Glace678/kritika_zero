// 【模块职责】为一个固定地床计算 HLL 面通量，只分配所选求解法使用的工作数组。
// 【上游入口与下游输出】ShallowWater 提供两阶段水深和动量；每一共享面向两侧施加相反质量。
// 【线程模型与不变量】每房间持有一份；固体掩码只读，稀疏面与稠密面遍历顺序相同。
// 【安全修改指南（供人类与轻量 AI 阅读）】先运行真实流体属性，再比对每种求解法的格点轨迹。
package org.jfzr.physics.fluid;

import java.util.Arrays;
import org.jfzr.physics.fluid.ShallowWater.State;
import static org.jfzr.physics.fluid.ShallowWater.DRY_TOLERANCE;
import static org.jfzr.physics.fluid.ShallowWater.GRAVITY;

/** Hydrostatic reconstruction, shared-face transport and closed outer boundaries. */
final class ShallowWaterFlux {
    private final int width;
    private final int height;
    private final double[] bed;
    private final boolean[] active;
    private final boolean symmetricHll;
    private final int[] sparseCells;
    private final int[] sparseXFaces;
    private final int[] sparseYFaces;
    private final double[] surface;
    private final double[] baseWave;
    private final double[] signalX;
    private final double[] signalY;
    private final double[] velocityX;
    private final double[] velocityY;

    ShallowWaterFlux(int width, int height, double[] bed, boolean[] active, boolean symmetricHll) {
        this.width = width;
        this.height = height;
        this.bed = bed;
        this.active = active;
        this.symmetricHll = symmetricHll;
        int wettable = sparseCount(active);
        if (wettable >= 0) {
            sparseCells = activeCellsInOrder(wettable);
            sparseXFaces = sparseFaces(1, height, width - 1);
            sparseYFaces = sparseFaces(width, height - 1, width);
        } else {
            sparseCells = null;
            sparseXFaces = null;
            sparseYFaces = null;
        }
        surface = new double[bed.length];
        velocityX = new double[bed.length];
        velocityY = new double[bed.length];
        signalX = symmetricHll ? new double[bed.length] : null;
        signalY = symmetricHll ? new double[bed.length] : null;
        baseWave = symmetricHll ? null : new double[bed.length];
    }

    private static int sparseCount(boolean[] mask) {
        if (mask == null) {
            return -1;
        }
        int wettable = 0;
        for (boolean usable : mask) {
            if (usable && ++wettable > mask.length / 4) {
                return -1;
            }
        }
        return wettable;
    }

    private int[] activeCellsInOrder(int wettable) {
        int[] cells = new int[wettable];
        int count = 0;
        for (int index = 0; index < active.length; index++) {
            if (active[index]) {
                cells[count++] = index;
            }
        }
        return cells;
    }

    private int[] sparseFaces(int stride, int rows, int columns) {
        // Preserve the dense traversal order and all active/solid wall faces.
        int[] faces = new int[Math.min(rows * columns, 2 * sparseCells.length)];
        int count = 0;
        for (int row = 0; row < rows; row++) {
            int start = row * width;
            for (int left = start; left < start + columns; left++) {
                if (active[left] || active[left + stride]) {
                    faces[count++] = left;
                }
            }
        }
        return count == faces.length ? faces : Arrays.copyOf(faces, count);
    }

    double prepare(State state) {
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
        double vx = 0.0;
        double vy = 0.0;
        double wave = depth > 0.0 ? Math.sqrt(GRAVITY * depth) : 0.0;
        if (!Double.isFinite(wave)) {
            wave = 0.0;
        }
        if (depth > DRY_TOLERANCE) {
            vx = state.qx[index] / depth;
            vy = state.qy[index] / depth;
            if (!Double.isFinite(vx) || !Double.isFinite(vy)
                    || !Double.isFinite(Math.abs(vx) + wave)
                    || !Double.isFinite(Math.abs(vy) + wave)) {
                state.qx[index] = 0.0;
                state.qy[index] = 0.0;
                vx = 0.0;
                vy = 0.0;
            }
        }
        velocityX[index] = vx;
        velocityY[index] = vy;
        double xSpeed = Math.abs(vx) + wave;
        double ySpeed = Math.abs(vy) + wave;
        if (symmetricHll) {
            signalX[index] = xSpeed;
            signalY[index] = ySpeed;
        } else {
            baseWave[index] = wave;
        }
        return Math.max(xSpeed, ySpeed);
    }

    void sweep(State input, State output, boolean alongX, double dtOverSpacing) {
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
        if (outwardVelocity == 0.0 || depth <= 0.0 || !Double.isFinite(depth)
                || !Double.isFinite(outwardVelocity) || !Double.isFinite(scale)) {
            return 0.0;
        }
        double waveSpeed = Math.abs(outwardVelocity) + Math.sqrt(GRAVITY * depth);
        if (!Double.isFinite(waveSpeed)) {
            return 0.0;
        }
        double pressure = scale * depth * outwardVelocity * (outwardVelocity + waveSpeed);
        return Double.isFinite(pressure) ? pressure : 0.0;
    }

}
