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
    if (halfExtent.x < 0 || halfExtent.y < 0 || halfExtent.z < 0) {
        throw std::invalid_argument("negative half extent");
    }
    return {Kind::box, halfExtent, {}, 0, {}};
}

Shape Shape::capsule(Vec start, Vec end, double radius) {
    if (!std::isfinite(radius) || radius < 0) {
        throw std::invalid_argument("invalid capsule radius");
    }
    return {Kind::capsule, start, end, radius, {}};
}

Shape Shape::hull(std::vector<Vec> vertices) {
    if (vertices.empty()) {
        throw std::invalid_argument("empty hull");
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

double interiorMargin(Vec anchor, Vec second, Vec third, Vec fourth) {
    Vec edgeOne = second - anchor;
    Vec edgeTwo = third - anchor;
    Vec edgeThree = fourth - anchor;
    Vec toZero = anchor * -1;
    Vec twoCrossThree = edgeTwo.cross(edgeThree);
    double determinant = edgeOne.dot(twoCrossThree);
    if (determinant == 0) {
        return -infinity;
    }
    double weightOne = toZero.dot(twoCrossThree) / determinant;
    double weightTwo = edgeOne.dot(toZero.cross(edgeThree)) / determinant;
    double weightThree = edgeOne.dot(edgeTwo.cross(toZero)) / determinant;
    double anchorWeight = ((1 - weightOne) - weightTwo) - weightThree;
    return std::min(std::min(anchorWeight, weightOne), std::min(weightTwo, weightThree));
}

static std::optional<Vec> projectLine(Vec anchor, Vec other) {
    Vec edge = other - anchor;
    double squared = edge.squared();
    if (!(squared > 0)) {
        return {};
    }
    double weight = -anchor.dot(edge) / squared;
    if (weight <= 0 || weight >= 1) {
        return {};
    }
    return edge.cross(anchor.cross(edge)) * (1 / squared);
}

static std::optional<Vec> projectPlane(Vec anchor, Vec second, Vec third) {
    Vec edgeOne = second - anchor;
    Vec edgeTwo = third - anchor;
    Vec normal = edgeOne.cross(edgeTwo);
    double squared = normal.squared();
    if (!(squared > 0)) {
        return {};
    }
    Vec toZero = anchor * -1;
    double weightOne = toZero.cross(edgeTwo).dot(normal) / squared;
    double weightTwo = edgeOne.cross(toZero).dot(normal) / squared;
    if (weightOne <= 0 || weightTwo <= 0 || weightOne + weightTwo >= 1) {
        return {};
    }
    return normal * (anchor.dot(normal) / squared);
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

static Projection projectSimplex(const std::vector<Vec>& vertices) {
    double bestSquared = infinity;
    Projection result{};
    for (unsigned mask = 1; mask < (1u << vertices.size()); mask++) {
        std::vector<Vec> feature = selectFeature(vertices, mask);
        std::optional<Vec> candidate = projectFeature(feature);
        if (candidate && candidate->squared() < bestSquared) {
            bestSquared = candidate->squared();
            result = {*candidate, std::move(feature)};
        }
    }
    if (result.feature.empty()) {
        throw std::runtime_error("no finite simplex projection");
    }
    return result;
}

static bool contains(const std::vector<Vec>& vertices, Vec point) {
    return std::any_of(vertices.begin(), vertices.end(), [point](Vec vertex) {
        return vertex.x == point.x && vertex.y == point.y && vertex.z == point.z;
    });
}

GjkResult distance(const Support& support, double tolerance) {
    if (!(tolerance > 0) || !std::isfinite(tolerance)) {
        throw std::invalid_argument("invalid distance tolerance");
    }
    constexpr int maxIterations = 64;
    std::vector<Vec> candidates{support(axisX)};
    std::vector<Vec> visited(candidates);
    double previousDistance = infinity;
    double bestLower = 0;
    Vec bestNormal{};
    for (int iteration = 1; iteration <= maxIterations; iteration++) {
        Projection projected = projectSimplex(candidates);
        double upper = projected.point.norm();
        if (upper <= tolerance) {
            return {GjkState::nearOrIntersecting, upper, 0, {}, std::move(projected.feature), iteration};
        }
        Vec normal = projected.point * (1 / upper);
        Vec next = support(normal * -1);
        double gap = normal.dot(next);
        if (gap > bestLower) {
            bestLower = gap;
            bestNormal = normal;
        }
        double lower = std::min(bestLower, upper);
        if (lower > 0 && upper - lower <= tolerance) {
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
