#pragma once

#include <algorithm>
#include <cmath>
#include <limits>
#include <stdexcept>
#include <type_traits>
#include <utility>
#include <vector>

namespace phase10::fluid {

/**
 * Closed rectangular finite-volume shallow-water patch. Units: metres and seconds; the conserved
 * momenta qx and qy are depth times velocity (m²/s). Bathymetry is fixed for the patch lifetime.
 * Hydrostatic reconstruction preserves resting lakes; HLL couples faces; SSP-RK2 advances time.
 * A single mass flux is applied with opposite signs to adjacent cells. Do not independently clip
 * positive depths or apply actor impulses as height additions. Instances are thread-confined.
 */
class ShallowWater final {
public:
    static constexpr double GRAVITY = 9.81;
    static constexpr double MIN_CELL_SPACING = 1e-3;
    struct Cell {
        double elevation;
        double depth;
        double qx;
        double qy;
    };

    struct Gradient {
        double x;
        double y;
    };

private:
    static constexpr double DRY_TOLERANCE = 1e-10;
    // Symmetric HLL cancels a donor cell's two opposite velocity terms (see PROOF.md).
    static constexpr double SYMMETRIC_CFL = 0.45;
    static constexpr double ASYMMETRIC_CFL = 0.225;
    // Anticipate mild growth in wave speed in the intermediate stage.
    static constexpr double PREDICTOR_MARGIN = 0.88;
    static constexpr int MAX_RETRIES = 64;

    struct State {
        std::vector<double> depth;
        std::vector<double> qx;
        std::vector<double> qy;

        explicit State(int count) : depth(count), qx(count), qy(count) {
        }
    };

    int columns;
    int rows;
    int count;
    double dx;
    double dy;
    std::vector<double> bed;
    std::vector<bool> activeMask;
    bool symmetricHll;
    State current;
    State intermediate;
    State advanced;
    std::vector<double> surface;
    std::vector<double> baseWave;
    std::vector<double> signalX;
    std::vector<double> signalY;
    std::vector<double> velocityX;
    std::vector<double> velocityY;

public:
    ShallowWater(int width, int height, double spacingX, double spacingY, const std::vector<double>& elevations,
            const std::vector<bool>& activeCells = std::vector<bool>(), bool useSymmetricHll = true)
            : columns(width), rows(height), count(cellCount(width, height, elevations)),
              dx(spacingX), dy(spacingY), bed(elevations), activeMask(activeCells), symmetricHll(useSymmetricHll),
              current(count), intermediate(count), advanced(count), surface(count), baseWave(count),
              signalX(count), signalY(count), velocityX(count), velocityY(count) {
        if (!isValidCellSpacing(dx, dy)) {
            throw std::invalid_argument("Invalid patch geometry");
        }
        if (!activeMask.empty() && activeMask.size() != bed.size()) {
            throw std::invalid_argument("Active-cell mask size mismatch");
        }
        for (double elevation : bed) {
            requireFinite(elevation);
        }
    }

private:
    static int cellCount(int width, int height, const std::vector<double>& elevations) {
        if (width < 1 || height < 1 || width > std::numeric_limits<int>::max() / height
                || elevations.size() != static_cast<std::size_t>(width * height)) {
            throw std::invalid_argument("Invalid patch geometry");
        }
        return width * height;
    }

public:
    void setCell(int x, int y, double depth, double qx, double qy) {
        int index = cellIndex(x, y);
        requireFinite(depth);
        requireFinite(qx);
        requireFinite(qy);
        if (!activeAt(index) && (depth != 0.0 || qx != 0.0 || qy != 0.0)) {
            throw std::invalid_argument("Inactive cell cannot contain water");
        }
        if (depth < 0.0 || (depth <= DRY_TOLERANCE && (qx != 0.0 || qy != 0.0))) {
            throw std::invalid_argument("Negative depth or nonzero momentum in a numerically dry cell");
        }
        if (depth > DRY_TOLERANCE
                && (!std::isfinite(qx / depth) || !std::isfinite(qy / depth)
                        || !std::isfinite(kinetic(depth, qx, qy)))) {
            throw std::invalid_argument("Extreme momentum in thin water cell");
        }
        current.depth[index] = depth;
        current.qx[index] = qx;
        current.qy[index] = qy;
    }

    void initializeLake(double level) {
        requireFinite(level);
        for (int index = 0; index < count; index++) {
            current.depth[index] = 0.0;
            if (activeAt(index)) {
                current.depth[index] = std::max(0.0, level - bed[index]);
            }
        }
        std::fill(current.qx.begin(), current.qx.end(), 0.0);
        std::fill(current.qy.begin(), current.qy.end(), 0.0);
    }

    Cell cell(int x, int y) const {
        int index = cellIndex(x, y);
        return Cell{bed[index], current.depth[index], current.qx[index], current.qy[index]};
    }

    bool active(int x, int y) const {
        return activeAt(cellIndex(x, y));
    }

private:
    bool activeAt(int index) const {
        return activeMask.empty() || activeMask[index];
    }

public:
    static bool isValidCellSpacing(double spacingX, double spacingY) {
        if (!std::isfinite(spacingX) || !std::isfinite(spacingY)
                || !(spacingX >= MIN_CELL_SPACING) || !(spacingY >= MIN_CELL_SPACING)) {
            return false;
        }
        double area = spacingX * spacingY;
        return std::isfinite(area) && area > 0.0;
    }

    int width() const {
        return columns;
    }

    int height() const {
        return rows;
    }

    double cellWidth() const {
        return dx;
    }

    double cellHeight() const {
        return dy;
    }

    /** Advances exactly one accepted SSP-RK2 substep, returning its duration in seconds. */
    double step(double upperBoundSeconds) {
        requireFinite(upperBoundSeconds);
        if (!(upperBoundSeconds > 0.0)) {
            throw std::invalid_argument("Positive time cap required");
        }
        double firstSpeed = prepare(current);
        double dt = std::min(upperBoundSeconds, PREDICTOR_MARGIN * stableStep(firstSpeed));
        for (int retry = 0; retry < MAX_RETRIES && dt > 0.0; retry++) {
            if (attemptStep(dt)) {
                std::swap(current, advanced);
                return dt;
            }
            dt *= 0.5;
            prepare(current);
        }
        throw std::runtime_error("Could not find an admissible SSP-RK2 step");
    }

private:
    bool attemptStep(double dt) {
        if (!euler(current, intermediate, dt)) {
            return false;
        }
        double secondSpeed = prepare(intermediate);
        if (dt > stableStep(secondSpeed) || !euler(intermediate, advanced, dt)) {
            return false;
        }
        for (int index = 0; index < count; index++) {
            advanced.depth[index] = 0.5 * current.depth[index] + 0.5 * advanced.depth[index];
            advanced.qx[index] = 0.5 * current.qx[index] + 0.5 * advanced.qx[index];
            advanced.qy[index] = 0.5 * current.qy[index] + 0.5 * advanced.qy[index];
            regularizeDryMomentum(advanced, index);
        }
        return true;
    }

    double stableStep(double speed) const {
        if (speed == 0.0) {
            return std::numeric_limits<double>::infinity();
        }
        double cfl = ASYMMETRIC_CFL;
        if (symmetricHll) {
            cfl = SYMMETRIC_CFL;
        }
        return cfl * std::min(dx, dy) / speed;
    }

    double prepare(const State& state) {
        double maxSpeed = 0.0;
        for (int index = 0; index < count; index++) {
            double depth = state.depth[index];
            surface[index] = depth + bed[index];
            velocityX[index] = 0.0;
            velocityY[index] = 0.0;
            if (depth > DRY_TOLERANCE) {
                velocityX[index] = state.qx[index] / depth;
                velocityY[index] = state.qy[index] / depth;
            }
            double wave = std::sqrt(GRAVITY * depth);
            baseWave[index] = wave;
            signalX[index] = std::abs(velocityX[index]) + wave;
            signalY[index] = std::abs(velocityY[index]) + wave;
            maxSpeed = std::max(maxSpeed, std::max(signalX[index], signalY[index]));
        }
        return maxSpeed;
    }

    bool euler(const State& input, State& output, double dt) {
        copy(input, output);
        sweep(input, output, true, dt / dx);
        sweep(input, output, false, dt / dy);
        for (int index = 0; index < count; index++) {
            if (!(output.depth[index] >= 0.0) || !std::isfinite(output.depth[index])
                    || !std::isfinite(output.qx[index]) || !std::isfinite(output.qy[index])) {
                return false;
            }
            regularizeDryMomentum(output, index);
        }
        return true;
    }

    void copy(const State& input, State& output) {
        std::copy(input.depth.begin(), input.depth.end(), output.depth.begin());
        std::copy(input.qx.begin(), input.qx.end(), output.qx.begin());
        std::copy(input.qy.begin(), input.qy.end(), output.qy.begin());
    }

    void sweep(const State& input, State& output, bool alongX, double dtOverSpacing) {
        int stride = columns;
        int rowCount = rows - 1;
        int columnCount = columns;
        const std::vector<double>* boundedSignal = &signalY;
        const std::vector<double>* normalVelocity = &velocityY;
        const std::vector<double>* tangentVelocity = &velocityX;
        std::vector<double>* normalMomentum = &output.qy;
        std::vector<double>* tangentMomentum = &output.qx;
        if (alongX) {
            stride = 1;
            rowCount = rows;
            columnCount = columns - 1;
            boundedSignal = &signalX;
            normalVelocity = &velocityX;
            tangentVelocity = &velocityY;
            normalMomentum = &output.qx;
            tangentMomentum = &output.qy;
        }
        sweepInterior(input, output, stride, rowCount, columnCount, dtOverSpacing,
                *normalVelocity, *tangentVelocity, *normalMomentum, *tangentMomentum, *boundedSignal);
        updateWalls(input, *normalVelocity, *normalMomentum, stride, alongX, dtOverSpacing);
    }

    void sweepInterior(const State& input, State& output, int stride, int rowCount, int columnCount,
            double scale, const std::vector<double>& normalVelocity, const std::vector<double>& tangentVelocity,
            std::vector<double>& normalMomentum,
            std::vector<double>& tangentMomentum, const std::vector<double>& boundedSignal) {
        for (int row = 0; row < rowCount; row++) {
            int start = row * columns;
            for (int left = start; left < start + columnCount; left++) {
                int right = left + stride;
                if (activeMask.empty() || (activeMask[left] && activeMask[right])) {
                    updateFace(input, output, left, right, scale, normalVelocity, tangentVelocity,
                            normalMomentum, tangentMomentum, boundedSignal);
                } else {
                    updateMaskWall(input, left, right, scale, normalVelocity, normalMomentum);
                }
            }
        }
    }

    void updateMaskWall(const State& input, int left, int right, double scale, const std::vector<double>& velocity,
            std::vector<double>& momentum) {
        if (activeMask[left]) {
            momentum[left] -= wallPressure(input.depth[left], velocity[left], scale);
        }
        if (activeMask[right]) {
            momentum[right] += wallPressure(input.depth[right], -velocity[right], scale);
        }
    }

    void updateFace(const State& input, State& output, int left, int right, double scale,
            const std::vector<double>& normalVelocity, const std::vector<double>& tangentVelocity,
            std::vector<double>& normalMomentum, std::vector<double>& tangentMomentum,
            const std::vector<double>& boundedSignal) {
        double leftDepth = input.depth[left];
        double rightDepth = input.depth[right];
        if (bed[left] < bed[right]) {
            leftDepth = std::max(0.0, surface[left] - bed[right]);
        } else if (bed[right] < bed[left]) {
            rightDepth = std::max(0.0, surface[right] - bed[left]);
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
            double signal = std::max(boundedSignal[left], boundedSignal[right]);
            double halfScale = 0.5 * scale;
            applyDonors(output, left, right, normalMomentum, tangentMomentum, tangentVelocity,
                    leftDepth, rightDepth, leftNormal, rightNormal, halfScale, halfScale, -signal, signal);
        } else {
            applyAsymmetricHll(output, left, right, scale, normalMomentum, tangentMomentum, tangentVelocity,
                    leftDepth, rightDepth, baseWave[left], baseWave[right], leftNormal, rightNormal);
        }
    }

    void applyAsymmetricHll(State& output, int left, int right, double scale, std::vector<double>& normalMomentum,
            std::vector<double>& tangentMomentum, const std::vector<double>& tangentVelocity,
            double leftDepth, double rightDepth, double leftWave, double rightWave,
            double leftNormal, double rightNormal) {
        double lowerSpeed = std::min(0.0, std::min(leftNormal - leftWave, rightNormal - rightWave));
        double upperSpeed = std::max(0.0, std::max(leftNormal + leftWave, rightNormal + rightWave));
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

    void applyDonors(State& output, int left, int right, std::vector<double>& normalMomentum,
            std::vector<double>& tangentMomentum, const std::vector<double>& tangentVelocity,
            double leftDepth, double rightDepth, double leftNormal, double rightNormal,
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

    void updateWalls(const State& input, const std::vector<double>& velocity, std::vector<double>& momentum,
            int stride, bool alongX, double scale) {
        int wallCount = columns;
        int firstStride = 1;
        int distance = (rows - 1) * stride;
        if (alongX) {
            wallCount = rows;
            firstStride = columns;
            distance = columns - 1;
        }
        for (int boundary = 0; boundary < wallCount; boundary++) {
            int first = boundary * firstStride;
            int last = first + distance;
            // Mirrored ghost states exchange normal momentum, but pass zero mass or tangential momentum.
            momentum[first] += wallPressure(input.depth[first], -velocity[first], scale);
            momentum[last] -= wallPressure(input.depth[last], velocity[last], scale);
        }
    }

    static double wallPressure(double depth, double outwardVelocity, double scale) {
        if (outwardVelocity == 0.0) {
            return 0.0;
        }
        double waveSpeed = std::abs(outwardVelocity) + std::sqrt(GRAVITY * depth);
        return scale * depth * outwardVelocity * (outwardVelocity + waveSpeed);
    }

    static void regularizeDryMomentum(State& state, int index) {
        if (state.depth[index] <= DRY_TOLERANCE) {
            state.qx[index] = 0.0;
            state.qy[index] = 0.0;
        }
    }

    /** Applies a horizontal momentum impulse per unit density (m⁴/s) and returns its kinetic work. */
public:
    double impulse(int x, int y, double impulseX, double impulseY) {
        requireFinite(impulseX);
        requireFinite(impulseY);
        int index = cellIndex(x, y);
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
    double dissipate(double dragPerSecond, double dt) {
        requireFinite(dragPerSecond);
        requireFinite(dt);
        if (dragPerSecond < 0.0 || dt < 0.0) {
            throw std::invalid_argument("Nonnegative drag and time required");
        }
        double factor = std::exp(-dragPerSecond * dt);
        if (factor == 1.0) {
            return 0.0;
        }
        double lossFraction = 1.0 - factor * factor;
        double lostEnergy = 0.0;
        for (int index = 0; index < count; index++) {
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

    Gradient gradient(int x, int y) const {
        cellIndex(x, y);
        int left = std::max(0, x - 1);
        int right = std::min(columns - 1, x + 1);
        int bottom = std::max(0, y - 1);
        int top = std::min(rows - 1, y + 1);
        double slopeX = 0.0;
        double slopeY = 0.0;
        if (!active(x, y)) {
            throw std::invalid_argument("A solid cell has no water normal");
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
        return Gradient{slopeX, slopeY};
    }

private:
    double surfaceAt(int x, int y) const {
        int index = cellIndex(x, y);
        return bed[index] + current.depth[index];
    }

public:
    double volume() const {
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
    double energy(double datum) const {
        requireFinite(datum);
        double energy = 0.0;
        for (int index = 0; index < count; index++) {
            double depth = current.depth[index];
            double cellKinetic = clampFinite(kinetic(depth, current.qx[index], current.qy[index]));
            double potential = clampFinite(GRAVITY * depth * (0.5 * depth + (bed[index] - datum)));
            energy = clampFinite(energy + clampFinite(cellKinetic + potential));
        }
        return clampFinite(energy * dx * dy);
    }

private:
    static double kinetic(double depth, double qx, double qy) {
        if (depth <= DRY_TOLERANCE) {
            return 0.0;
        }
        double vx = qx / depth;
        double vy = qy / depth;
        return (0.5 * qx) * vx + (0.5 * qy) * vy;
    }

    static double clampFinite(double value) {
        if (std::isfinite(value)) {
            return value;
        }
        if (std::isinf(value)) {
            return std::copysign(std::numeric_limits<double>::max(), value);
        }
        return std::numeric_limits<double>::max();
    }

    int cellIndex(int x, int y) const {
        if (x < 0 || x >= columns || y < 0 || y >= rows) {
            throw std::out_of_range("Point outside the water patch");
        }
        return y * columns + x;
    }

    static void requireFinite(double value) {
        if (!std::isfinite(value)) {
            throw std::invalid_argument("Nonfinite fluid input");
        }
    }
};

static_assert(std::numeric_limits<double>::is_iec559,
        "ShallowWater requires IEEE-754 binary64 double");
static_assert(sizeof(ShallowWater::Cell) == 32,
        "ShallowWater::Cell ABI size must be 32 bytes");
static_assert(alignof(ShallowWater::Cell) == 8,
        "ShallowWater::Cell ABI alignment must be 8 bytes");
static_assert(std::is_standard_layout_v<ShallowWater::Cell>,
        "ShallowWater::Cell must be standard-layout");
static_assert(std::is_trivially_copyable_v<ShallowWater::Cell>,
        "ShallowWater::Cell must be trivially copyable");
static_assert(sizeof(ShallowWater::Gradient) == 16,
        "ShallowWater::Gradient ABI size must be 16 bytes");

} // namespace phase10::fluid
