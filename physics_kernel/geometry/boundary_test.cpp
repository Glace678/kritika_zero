#include "geometry.hpp"

#include <cmath>
#include <iostream>
#include <limits>
#include <stdexcept>
#include <string>
#include <vector>

namespace pg = phase10::geometry;

namespace {

constexpr double kNaN = std::numeric_limits<double>::quiet_NaN();
constexpr double kPosInf = std::numeric_limits<double>::infinity();
constexpr double kNegInf = -std::numeric_limits<double>::infinity();
constexpr double kMaxDouble = std::numeric_limits<double>::max();

void require(bool condition, const std::string& message) {
    if (!condition) {
        throw std::runtime_error("boundary assertion failed: " + message);
    }
}

template <typename Fn>
void expectInvalidArgument(Fn&& fn, const std::string& label) {
    try {
        fn();
    } catch (const std::invalid_argument&) {
        return;
    }
    throw std::runtime_error("expected std::invalid_argument for: " + label);
}

void checkInvalidBoundsRejected() {
    const std::vector<std::pair<std::string, pg::Bounds>> invalidCases = {
        {"NaN min.x", {{kNaN, 0, 0}, {1, 1, 1}}},
        {"NaN min.y", {{0, kNaN, 0}, {1, 1, 1}}},
        {"NaN min.z", {{0, 0, kNaN}, {1, 1, 1}}},
        {"NaN max.x", {{0, 0, 0}, {kNaN, 1, 1}}},
        {"NaN max.y", {{0, 0, 0}, {1, kNaN, 1}}},
        {"NaN max.z", {{0, 0, 0}, {1, 1, kNaN}}},
        {"+Inf min.x", {{kPosInf, 0, 0}, {kPosInf, 1, 1}}},
        {"-Inf min.x", {{kNegInf, 0, 0}, {1, 1, 1}}},
        {"+Inf max.z", {{0, 0, 0}, {1, 1, kPosInf}}},
        {"inverted x", {{2, 0, 0}, {1, 1, 1}}},
        {"inverted y", {{0, 2, 0}, {1, 1, 1}}},
        {"inverted z", {{0, 0, 2}, {1, 1, 1}}},
    };
    for (const auto& [label, badBounds] : invalidCases) {
        std::vector<pg::Bounds> scene;
        for (int i = 0; i < 8; i++) {
            double x = static_cast<double>(i * 3);
            scene.push_back({{x, 0, 0}, {x + 1, 1, 1}});
        }
        scene.push_back(badBounds);
        expectInvalidArgument([&]() { pg::SahBvh tree(scene); }, "bounds " + label);
    }
}

void checkInvalidSweepsRejected() {
    pg::SahBvh tree({{{1, -1, -1}, {2, 1, 1}}});
    auto workspace = tree.workspace();
    const std::vector<std::pair<std::string, pg::Sweep>> invalidSweeps = {
        {"NaN origin", {{kNaN, 0, 0}, {1, 0, 0}, {0, 0, 0}, 2}},
        {"+Inf origin", {{kPosInf, 0, 0}, {1, 0, 0}, {0, 0, 0}, 2}},
        {"NaN velocity", {{0, 0, 0}, {kNaN, 0, 0}, {0, 0, 0}, 2}},
        {"-Inf velocity", {{0, 0, 0}, {kNegInf, 0, 0}, {0, 0, 0}, 2}},
        {"NaN halfExtent", {{0, 0, 0}, {1, 0, 0}, {0, kNaN, 0}, 2}},
        {"+Inf halfExtent", {{0, 0, 0}, {1, 0, 0}, {0, 0, kPosInf}, 2}},
        {"negative halfExtent.x", {{0, 0, 0}, {1, 0, 0}, {-0.1, 0, 0}, 2}},
        {"negative halfExtent.y", {{0, 0, 0}, {1, 0, 0}, {0, -0.1, 0}, 2}},
        {"negative halfExtent.z", {{0, 0, 0}, {1, 0, 0}, {0, 0, -0.1}, 2}},
        {"negative duration", {{0, 0, 0}, {1, 0, 0}, {0, 0, 0}, -1e-6}},
        {"NaN duration", {{0, 0, 0}, {1, 0, 0}, {0, 0, 0}, kNaN}},
        {"+Inf duration", {{0, 0, 0}, {1, 0, 0}, {0, 0, 0}, kPosInf}},
    };
    for (const auto& [label, sweep] : invalidSweeps) {
        expectInvalidArgument([&]() { (void)tree.nearest(sweep, workspace); }, "nearest " + label);
        expectInvalidArgument([&]() { (void)tree.nearestLinear(sweep); }, "nearestLinear " + label);
    }
}

void checkEmptySceneBehavior() {
    pg::SahBvh empty({});
    auto workspace = empty.workspace();
    pg::Sweep valid{{0, 0, 0}, {1, 0, 0}, {0, 0, 0}, 3.5};
    pg::Hit bvhHit = empty.nearest(valid, workspace);
    pg::Hit linearHit = empty.nearestLinear(valid);
    require(bvhHit.id == -1 && bvhHit.time == 3.5, "empty BVH valid sweep");
    require(linearHit.id == -1 && linearHit.time == 3.5, "empty linear valid sweep");

    pg::Sweep invalid{{kNaN, 0, 0}, {1, 0, 0}, {0, 0, 0}, 1.0};
    expectInvalidArgument([&]() { (void)empty.nearest(invalid, workspace); }, "empty nearest NaN");
    expectInvalidArgument([&]() { (void)empty.nearestLinear(invalid); }, "empty nearestLinear NaN");
}

void checkDegenerateAndStaticQueries() {
    std::vector<pg::Bounds> degenerate = {
        {{2, 0, 0}, {2, 0, 0}},
        {{4, -1, -1}, {4, 1, 1}},
        {{0, 0, 0}, {0, 0, 0}},
    };
    pg::SahBvh tree(degenerate);
    auto workspace = tree.workspace();

    pg::Sweep staticOverlap{{0, 0, 0}, {0, 0, 0}, {0, 0, 0}, 0.0};
    pg::Hit hit0 = tree.nearest(staticOverlap, workspace);
    pg::Hit lin0 = tree.nearestLinear(staticOverlap);
    require(hit0.id == 2 && hit0.time == 0.0, "static point overlap BVH");
    require(lin0.id == hit0.id && lin0.time == hit0.time, "static point overlap equivalence");

    pg::Sweep negZeroDuration{{0, 0, 0}, {1, 0, 0}, {0, 0, 0}, -0.0};
    pg::Hit hitNegZero = tree.nearest(negZeroDuration, workspace);
    require(hitNegZero.id == 2 && hitNegZero.time == 0.0, "negative-zero duration allowed");

    pg::Sweep rayHit{{1, 0, 0}, {1, 0, 0}, {0, 0, 0}, 5.0};
    pg::Hit hitRay = tree.nearest(rayHit, workspace);
    pg::Hit linRay = tree.nearestLinear(rayHit);
    require(hitRay.id == 0 && hitRay.time == 1.0, "ray hits zero-volume point");
    require(linRay.id == hitRay.id && linRay.time == hitRay.time, "ray point equivalence");
}

void checkExtremeFiniteBoundsAndEquivalence() {
    std::vector<pg::Bounds> extreme;
    for (int i = 0; i < 6; i++) {
        extreme.push_back({{-kMaxDouble, static_cast<double>(i), 0}, {-kMaxDouble * 0.5, static_cast<double>(i) + 1, 1}});
        extreme.push_back({{kMaxDouble * 0.5, static_cast<double>(i), 0}, {kMaxDouble, static_cast<double>(i) + 1, 1}});
    }
    pg::SahBvh extremeTree(extreme);
    auto extremeWs = extremeTree.workspace();
    pg::Sweep miss{{0, 0, 0}, {0, 0, 1}, {0, 0, 0}, 1.0};
    require(extremeTree.nearest(miss, extremeWs).id == -1, "extreme finite bounds query");

    std::vector<pg::Bounds> grid;
    for (int i = 0; i < 64; i++) {
        double x = static_cast<double>((i % 4) * 3);
        double y = static_cast<double>(((i / 4) % 4) * 3);
        double z = static_cast<double>((i / 16) * 3);
        grid.push_back({{x, y, z}, {x + 1.0, y + 1.0, z + 1.0}});
    }
    pg::SahBvh gridTree(grid);
    auto ws = gridTree.workspace();
    const std::vector<pg::Sweep> sweeps = {
        {{-2, 0.5, 0.5}, {1, 0, 0}, {0, 0, 0}, 20},
        {{0.5, -2, 3.5}, {0, 1, 0}, {0.2, 0.2, 0.2}, 20},
        {{-1, -1, -1}, {1, 1, 1}, {0.1, 0.1, 0.1}, 30},
        {{100, 100, 100}, {1, 0, 0}, {0, 0, 0}, 5},
    };
    for (const pg::Sweep& sweep : sweeps) {
        pg::Hit a = gridTree.nearest(sweep, ws);
        pg::Hit b = gridTree.nearestLinear(sweep);
        require(a.id == b.id && a.time == b.time, "grid BVH/linear equivalence");
    }
}

}  // namespace

int main() {
    checkInvalidBoundsRejected();
    checkInvalidSweepsRejected();
    checkEmptySceneBehavior();
    checkDegenerateAndStaticQueries();
    checkExtremeFiniteBoundsAndEquivalence();
    std::cout << "BVH_BOUNDARY_OK\n";
    return 0;
}
