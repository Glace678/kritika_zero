#include "geometry.hpp"

#include <algorithm>
#include <cmath>
#include <optional>
#include <stdexcept>
#include <utility>

namespace phase10::geometry {

// Metres, seconds and local-pivot radians. Keep operation order paired with Java and
// compile without fast-math/FMA contraction. Inputs must be finite and game-scale.
Vec Vec::operator+(Vec other) const {
    return {x + other.x, y + other.y, z + other.z};
}

Vec Vec::operator-(Vec other) const {
    return {x - other.x, y - other.y, z - other.z};
}

Vec Vec::operator*(double scalar) const {
    return {x * scalar, y * scalar, z * scalar};
}

double Vec::dot(Vec other) const {
    return (x * other.x + y * other.y) + z * other.z;
}

Vec Vec::cross(Vec other) const {
    return {y * other.z - z * other.y, z * other.x - x * other.z, x * other.y - y * other.x};
}

double Vec::squared() const {
    return dot(*this);
}

double Vec::norm() const {
    return std::sqrt(squared());
}

Vec Vec::unit() const {
    double length = norm();
    if (!(length > 0)) {
        throw std::invalid_argument("zero direction");
    }
    return *this * (1 / length);
}

double Vec::axis(int index) const {
    switch (index) {
        case 0:
            return x;
        case 1:
            return y;
        case 2:
            return z;
        default:
            throw std::invalid_argument("axis");
    }
}

Shape Shape::box(Vec halfExtent) {
    if (!isFinite(halfExtent)) {
        throw std::invalid_argument("non-finite half extent");
    }
    if (halfExtent.x < 0 || halfExtent.y < 0 || halfExtent.z < 0) {
        throw std::invalid_argument("negative half extent");
    }
    return {Kind::box, halfExtent, {}, 0, {}};
}

Shape Shape::capsule(Vec start, Vec end, double radius) {
    if (!isFinite(start) || !isFinite(end)) {
        throw std::invalid_argument("non-finite capsule endpoints");
    }
    if (!std::isfinite(radius) || radius < 0) {
        throw std::invalid_argument("invalid capsule radius");
    }
    return {Kind::capsule, start, end, radius, {}};
}

Shape Shape::hull(std::vector<Vec> vertices) {
    if (vertices.empty()) {
        throw std::invalid_argument("empty hull");
    }
    for (const Vec& vertex : vertices) {
        if (!isFinite(vertex)) {
            throw std::invalid_argument("non-finite hull vertex");
        }
    }
    return {Kind::hull, {}, {}, 0, std::move(vertices)};
}

static double corner(double extent, double component) {
    if (component < 0) {
        return -extent;
    }
    return extent;
}

Vec Shape::support(Vec direction) const {
    if (!isFinite(direction)) {
        throw std::invalid_argument("non-finite direction");
    }
    if (kind == Kind::box) {
        return {corner(first.x, direction.x), corner(first.y, direction.y), corner(first.z, direction.z)};
    }
    if (kind == Kind::capsule) {
        Vec endpoint = first;
        if ((second - first).dot(direction) > 0) {
            endpoint = second;
        }
        if (thickness == 0 || direction.squared() == 0) {
            return endpoint;
        }
        return endpoint + direction.unit() * thickness;
    }
    if (points.empty()) {
        throw std::invalid_argument("empty hull");
    }
    Vec best = points.front();
    double bestProjection = best.dot(direction);
    for (const Vec point : points) {
        double projection = point.dot(direction);
        if (projection > bestProjection) {
            best = point;
            bestProjection = projection;
        }
    }
    return best;
}

double Shape::radius() const {
    if (kind == Kind::box) {
        return first.norm();
    }
    if (kind == Kind::capsule) {
        return std::max(first.norm(), second.norm()) + thickness;
    }
    double result = 0;
    for (Vec point : points) {
        result = std::max(result, point.norm());
    }
    return result;
}

static Vec rotate(Vec vector, Vec axis, double cosine, double sine) {
    return (vector * cosine + axis.cross(vector) * sine)
            + axis * (axis.dot(vector) * (1 - cosine));
}

Vec Motion::offsetSupport(Vec direction, double time) const {
    double rotation = angle + angularSpeed * time;
    if (rotation == 0) {
        return shape.support(direction);
    }
    double cosine = std::cos(rotation);
    double sine = std::sin(rotation);
    Vec unitAxis = axis.unit();
    Vec localDirection = rotate(direction, unitAxis, cosine, -sine);
    return rotate(shape.support(localDirection), unitAxis, cosine, sine);
}

Support difference(const Motion& first, const Motion& second, double time) {
    Vec gap = (first.origin - second.origin) + (first.velocity - second.velocity) * time;
    return [first, second, gap, time](Vec direction) {
        return gap + (first.offsetSupport(direction, time) - second.offsetSupport(direction * -1, time));
    };
}

bool containsOriginStrictly(Vec anchor, Vec second, Vec third, Vec fourth) {
    int sign = orient3(anchor, second, third, fourth);
    return sign != 0
            && orient3({}, second, third, fourth) == sign
            && orient3(anchor, {}, third, fourth) == sign
            && orient3(anchor, second, {}, fourth) == sign
            && orient3(anchor, second, third, {}) == sign;
}

static double maxComponentAbs(Vec value) {
    return std::max(std::abs(value.x), std::max(std::abs(value.y), std::abs(value.z)));
}

static int scaleShift(double value) {
    int exp = 0;
    std::frexp(value, &exp);
    return 1 - exp;
}

static Vec scaleVec(Vec value, int shift) {
    return {std::ldexp(value.x, shift), std::ldexp(value.y, shift), std::ldexp(value.z, shift)};
}

struct ScaledNorm {
    double length;
    Vec unit;
};

static ScaledNorm scaledLengthAndUnit(Vec value) {
    double maxAbs = maxComponentAbs(value);
    if (maxAbs == 0.0) {
        return {0.0, {}};
    }
    int shift = scaleShift(maxAbs);
    Vec scaled = scaleVec(value, shift);
    double scaledLen = scaled.norm();
    return {std::ldexp(scaledLen, -shift), scaled * (1.0 / scaledLen)};
}

double interiorMargin(Vec anchor, Vec second, Vec third, Vec fourth) {
    double scale = std::max(std::max(maxComponentAbs(anchor), maxComponentAbs(second)),
                            std::max(maxComponentAbs(third), maxComponentAbs(fourth)));
    if (scale == 0.0) {
        return -infinity;
    }
    if (scale < 1e-70 || scale > 1e70) {
        int shift = scaleShift(scale);
        anchor = scaleVec(anchor, shift);
        second = scaleVec(second, shift);
        third = scaleVec(third, shift);
        fourth = scaleVec(fourth, shift);
    }
    Vec edgeOne = second - anchor;
    Vec edgeTwo = third - anchor;
    Vec edgeThree = fourth - anchor;
    Vec toZero = anchor * -1;
    Vec twoCrossThree = edgeTwo.cross(edgeThree);
    double determinant = edgeOne.dot(twoCrossThree);
    if (determinant == 0 || !std::isfinite(determinant)) {
        return -infinity;
    }
    double weightOne = toZero.dot(twoCrossThree) / determinant;
    double weightTwo = edgeOne.dot(toZero.cross(edgeThree)) / determinant;
    double weightThree = edgeOne.dot(edgeTwo.cross(toZero)) / determinant;
    double anchorWeight = ((1 - weightOne) - weightTwo) - weightThree;
    double result = std::min(std::min(anchorWeight, weightOne), std::min(weightTwo, weightThree));
    return std::isfinite(result) && std::isfinite(anchorWeight) ? result : -infinity;
}

static std::optional<Vec> projectLine(Vec anchor, Vec other) {
    Vec edge = other - anchor;
    double squared = edge.squared();
    if (!(squared > 0) || !std::isfinite(squared)) {
        return {};
    }
    double weight = -anchor.dot(edge) / squared;
    if (!(weight > 0 && weight < 1)) {
        return {};
    }
    Vec projected = edge.cross(anchor.cross(edge)) * (1 / squared);
    return isFinite(projected) ? std::optional<Vec>{projected} : std::nullopt;
}

static std::optional<Vec> projectPlane(Vec anchor, Vec second, Vec third) {
    Vec edgeOne = second - anchor;
    Vec edgeTwo = third - anchor;
    Vec normal = edgeOne.cross(edgeTwo);
    double squared = normal.squared();
    if (!(squared > 0) || !std::isfinite(squared)) {
        return {};
    }
    Vec toZero = anchor * -1;
    double weightOne = toZero.cross(edgeTwo).dot(normal) / squared;
    double weightTwo = edgeOne.cross(toZero).dot(normal) / squared;
    if (!(weightOne > 0 && weightTwo > 0 && weightOne + weightTwo < 1)) {
        return {};
    }
    Vec projected = normal * (anchor.dot(normal) / squared);
    return isFinite(projected) ? std::optional<Vec>{projected} : std::nullopt;
}

static std::optional<Vec> projectFeature(const std::vector<Vec>& feature) {
    switch (feature.size()) {
        case 1:
            return feature.front();
        case 2:
            return projectLine(feature[0], feature[1]);
        case 3:
            return projectPlane(feature[0], feature[1], feature[2]);
        case 4:
            if (containsOriginStrictly(feature[0], feature[1], feature[2], feature[3])) {
                return Vec{};
            }
            return {};
        default:
            throw std::invalid_argument("unsupported simplex size");
    }
}

struct Projection {
    Vec point;
    std::vector<Vec> feature;
};

static std::vector<Vec> selectFeature(const std::vector<Vec>& vertices, unsigned mask) {
    std::vector<Vec> result;
    result.reserve(4);
    for (unsigned index = 0; index < vertices.size(); index++) {
        if ((mask & (1u << index)) != 0) {
            result.push_back(vertices[index]);
        }
    }
    return result;
}

static Projection unscaleProjection(Vec closestPoint, int shift,
                                    const std::vector<Vec>& vertices, unsigned mask) {
    std::vector<Vec> selected = selectFeature(vertices, mask);
    if (shift == 0) {
        return {closestPoint, std::move(selected)};
    }
    Vec unscaled = scaleVec(closestPoint, -shift);
    if (isFinite(unscaled)) {
        return {unscaled, std::move(selected)};
    }
    Vec nearest = selected.front();
    double bestNorm = scaledLengthAndUnit(nearest).length;
    for (std::size_t idx = 1; idx < selected.size(); idx++) {
        double candidateNorm = scaledLengthAndUnit(selected[idx]).length;
        if (candidateNorm < bestNorm) {
            nearest = selected[idx];
            bestNorm = candidateNorm;
        }
    }
    return {nearest, {nearest}};
}

static Projection projectSimplex(const std::vector<Vec>& vertices) {
    double maxAbs = 0.0;
    for (Vec vertex : vertices) {
        maxAbs = std::max(maxAbs, maxComponentAbs(vertex));
    }
    int shift = maxAbs > 0.0 ? scaleShift(maxAbs) : 0;
    std::vector<Vec> working;
    working.reserve(vertices.size());
    for (Vec vertex : vertices) {
        working.push_back(shift == 0 ? vertex : scaleVec(vertex, shift));
    }
    double bestNorm = infinity;
    Vec closestPoint{};
    unsigned closestMask = 0;
    for (unsigned mask = 1; mask < (1u << working.size()); mask++) {
        if (std::optional<Vec> candidate = projectFeature(selectFeature(working, mask))) {
            double dist = candidate->norm();
            if (std::isfinite(dist) && dist < bestNorm) {
                bestNorm = dist;
                closestPoint = *candidate;
                closestMask = mask;
            }
        }
    }
    if (closestMask == 0) {
        throw std::runtime_error("no finite simplex projection");
    }
    return unscaleProjection(closestPoint, shift, vertices, closestMask);
}

static bool contains(const std::vector<Vec>& vertices, Vec point) {
    return std::any_of(vertices.begin(), vertices.end(), [point](Vec vertex) {
        return vertex.x == point.x && vertex.y == point.y && vertex.z == point.z;
    });
}

static Vec sampleSupport(const Support& support, Vec direction) {
    Vec point = support(direction);
    if (!isFinite(point)) {
        throw std::invalid_argument("non-finite support point");
    }
    return point;
}

static void validateMotion(const Motion& motion) {
    if (!isFinite(motion.origin) || !isFinite(motion.velocity) || !isFinite(motion.axis)
            || !std::isfinite(motion.angle) || !std::isfinite(motion.angularSpeed)) {
        throw std::invalid_argument("non-finite motion");
    }
}

GjkResult distance(const Support& support, double tolerance) {
    if (!support) {
        throw std::invalid_argument("null support");
    }
    if (!(tolerance > 0) || !std::isfinite(tolerance)) {
        throw std::invalid_argument("invalid distance tolerance");
    }
    constexpr int maxIterations = 64;
    std::vector<Vec> candidates{sampleSupport(support, axisX)};
    std::vector<Vec> visited(candidates);
    double previousDistance = infinity;
    double bestLower = 0;
    Vec bestNormal{};
    for (int iteration = 1; iteration <= maxIterations; iteration++) {
        Projection projected = projectSimplex(candidates);
        ScaledNorm measured = scaledLengthAndUnit(projected.point);
        double upper = measured.length;
        if (!std::isfinite(upper)) {
            return {GjkState::unresolved, upper, bestLower, bestNormal, std::move(projected.feature), iteration};
        }
        if (upper <= tolerance) {
            return {GjkState::nearOrIntersecting, upper, 0, {}, std::move(projected.feature), iteration};
        }
        Vec normal = measured.unit;
        Vec next = sampleSupport(support, normal * -1);
        double gap = normal.dot(next);
        if (gap > bestLower) {
            bestLower = gap;
            bestNormal = normal;
        }
        double lower = std::min(bestLower, upper);
        double effectiveTolerance = std::max(tolerance, std::max(1.0, upper) * 0x1p-48);
        if (lower > 0 && upper - lower <= effectiveTolerance) {
            return {GjkState::separated, upper, lower, bestNormal, std::move(projected.feature), iteration};
        }
        if (upper >= previousDistance || contains(visited, next) || iteration == maxIterations) {
            return {GjkState::unresolved, upper, lower, bestNormal, std::move(projected.feature), iteration};
        }
        previousDistance = upper;
        visited.push_back(next);
        candidates = std::move(projected.feature);
        candidates.push_back(next);
    }
    throw std::logic_error("unreachable GJK iteration guard");
}

CcdResult firstContact(const Motion& first, const Motion& second, double duration,
                       double clearance, double distanceTolerance) {
    validateMotion(first);
    validateMotion(second);
    if (!std::isfinite(duration) || duration < 0 || !std::isfinite(clearance)
            || !std::isfinite(distanceTolerance) || !(clearance > distanceTolerance)
            || !(distanceTolerance > 0)) {
        throw std::invalid_argument("invalid time or clearance");
    }
    Vec velocity = first.velocity - second.velocity;
    double rotationalSpeed = std::abs(first.angularSpeed) * first.shape.radius()
            + std::abs(second.angularSpeed) * second.shape.radius();
    constexpr int maxIterations = 160;
    double time = 0;
    double upper = 0;
    for (int iteration = 1; iteration <= maxIterations; iteration++) {
        GjkResult gap = distance(difference(first, second, time), distanceTolerance);
        upper = gap.distance;
        if (upper <= clearance) {
            return {CcdState::contact, time, upper, iteration};
        }
        double lower = std::nextafter(gap.lowerBound, -infinity);
        if (lower <= clearance) {
            return {CcdState::potentialContact, time, upper, iteration};
        }
        double speed = std::nextafter(rotationalSpeed - velocity.dot(gap.normal), infinity);
        if (speed <= 0) {
            return {CcdState::clear, duration, upper, iteration};
        }
        double step = std::nextafter((lower - clearance) / speed, -infinity);
        double nextTime = std::nextafter(time + step, -infinity);
        if (nextTime > duration || time == duration) {
            return {CcdState::clear, duration, upper, iteration};
        }
        if (nextTime <= time || upper - clearance <= distanceTolerance) {
            return {CcdState::potentialContact, time, upper, iteration};
        }
        time = nextTime;
    }
    return {CcdState::potentialContact, time, upper, maxIterations};
}


ContactInterval bracketedContact(const Motion& first, const Motion& second, double duration,
                                 double clearance, double distanceTolerance, double timeTolerance) {
    if (!std::isfinite(timeTolerance) || !(timeTolerance > 0)) {
        throw std::invalid_argument("invalid time tolerance");
    }
    CcdResult advance = firstContact(first, second, duration, clearance, distanceTolerance);
    if (advance.state == CcdState::clear) {
        return {advance, infinity};
    }
    if (advance.state == CcdState::contact) {
        return {advance, advance.time};
    }
    double probeTime = std::min(duration, std::nextafter(advance.time + timeTolerance, -infinity));
    if (probeTime > advance.time) {
        GjkResult probe = distance(difference(first, second, probeTime), distanceTolerance);
        if (probe.distance <= clearance) {
            return {advance, probeTime};
        }
    }
    return {advance, infinity};
}

}
