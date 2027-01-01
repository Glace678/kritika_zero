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

void checkVecOverflowSafeNormAndUnit() {
    pg::Vec huge{1e200, 0, 0};
    require(huge.norm() == 1e200, "huge Vec norm");
    pg::Vec hugeUnit = huge.unit();
    require(hugeUnit.x == 1.0 && hugeUnit.y == 0.0 && hugeUnit.z == 0.0, "huge Vec unit");

    pg::Vec tiny{1e-200, 0, 0};
    require(tiny.norm() == 1e-200, "tiny Vec norm");
    pg::Vec tinyUnit = tiny.unit();
    require(tinyUnit.x == 1.0 && tinyUnit.y == 0.0 && tinyUnit.z == 0.0, "tiny Vec unit");

    pg::Vec hugeDiag{3e200, 4e200, 0};
    require(std::abs(hugeDiag.norm() - 5e200) <= 1e186, "huge diagonal Vec norm");
    pg::Vec hugeDiagUnit = hugeDiag.unit();
    require(std::abs(hugeDiagUnit.x - 0.6) < 1e-15 && std::abs(hugeDiagUnit.y - 0.8) < 1e-15,
            "huge diagonal Vec unit");

    pg::Vec tinyDiag{3e-200, 4e-200, 0};
    require(std::abs(tinyDiag.norm() - 5e-200) <= 1e-214, "tiny diagonal Vec norm");
    pg::Vec tinyDiagUnit = tinyDiag.unit();
    require(std::abs(tinyDiagUnit.x - 0.6) < 1e-15 && std::abs(tinyDiagUnit.y - 0.8) < 1e-15,
            "tiny diagonal Vec unit");

    pg::Vec zero{0, 0, 0};
    require(zero.norm() == 0.0, "zero Vec norm");
    expectInvalidArgument([&]() { (void)zero.unit(); }, "zero Vec unit");
    expectInvalidArgument([&]() { (void)pg::Vec{kNaN, 0, 0}.unit(); }, "NaN Vec unit");
}

void checkLargeScaleBvhAndExtremeEntryTime() {
    std::vector<pg::Bounds> largeBoxes;
    largeBoxes.reserve(32);
    for (int i = 0; i < 32; i++) {
        double base = static_cast<double>(i) * 1e160;
        largeBoxes.push_back({{base, 0.0, 0.0}, {base + 1e155, 1e155, 1e155}});
    }
    pg::SahBvh largeTree(largeBoxes);
    auto largeWs = largeTree.workspace();
    pg::Sweep hitFirst{{-1e155, 5e154, 5e154}, {1e155, 0, 0}, {0, 0, 0}, 5.0};
    pg::Hit bvhHit = largeTree.nearest(hitFirst, largeWs);
    pg::Hit linearHit = largeTree.nearestLinear(hitFirst);
    require(bvhHit.id == 0 && bvhHit.time == 1.0, "large-scale 32-box BVH hit");
    require(bvhHit.id == linearHit.id && bvhHit.time == linearHit.time, "large-scale BVH/linear equivalence");
    require(bvhHit.nodeTests > 1 && bvhHit.primitiveTests < 32,
            "large-scale 32-box BVH must split hierarchically");

    pg::Bounds extremeBox{{1e308, -1.0, -1.0}, {1.5e308, 1.0, 1.0}};
    pg::Sweep extremeSweep{{-1e308, 0.0, 0.0}, {1e308, 0.0, 0.0}, {0.0, 0.0, 0.0}, 5.0};
    require(extremeBox.entryTime(extremeSweep, 5.0) == 2.0, "extreme Bounds::entryTime == 2.0");
    pg::SahBvh singleExtreme({extremeBox});
    auto singleWs = singleExtreme.workspace();
    pg::Hit extremeBvh = singleExtreme.nearest(extremeSweep, singleWs);
    pg::Hit extremeLin = singleExtreme.nearestLinear(extremeSweep);
    require(extremeBvh.id == 0 && extremeBvh.time == 2.0, "extreme BVH hit == 2.0");
    require(extremeLin.id == 0 && extremeLin.time == 2.0, "extreme linear hit == 2.0");

    // 0.25 scaling underflows denorm_min velocity to 0.0; must keep sign-correct miss without NaN
    double subnormal = std::numeric_limits<double>::denorm_min();
    pg::Sweep tinyVelMiss{{-1e308, 0.0, 0.0}, {subnormal, 0.0, 0.0}, {0.0, 0.0, 0.0}, 5.0};
    require(std::isinf(extremeBox.entryTime(tinyVelMiss, 5.0)), "subnormal velocity miss must return +Inf");
}

void checkFirstContactVelocityOverflow() {
    pg::Shape unitBox = pg::Shape::box({1, 1, 1});
    pg::Motion first{unitBox, {0, 0, 0}, {1e308, 0, 0}};
    pg::Motion second{unitBox, {10, 0, 0}, {-1e308, 0, 0}};
    pg::CcdResult result = pg::firstContact(first, second, 1.0, 1e-6, 1e-9);
    require(result.state == pg::CcdState::potentialContact && result.time == 0.0,
            "velocity-difference overflow separated must degrade to potentialContact");

    pg::Motion overlapping{unitBox, {0.5, 0, 0}, {-1e308, 0, 0}};
    pg::CcdResult overlapResult = pg::firstContact(first, overlapping, 1.0, 1e-6, 1e-9);
    require(overlapResult.state == pg::CcdState::contact && overlapResult.time == 0.0,
            "velocity-difference overflow overlapping at t=0 must report contact");
}

void checkEpaEntryInvariants() {
    pg::Shape unitBox = pg::Shape::box({1, 1, 1});
    pg::Motion m1{unitBox, {0, 0, 0}};
    pg::Motion m2{unitBox, {0.5, 0, 0}};
    pg::Support validSupport = pg::difference(m1, m2, 0);
    pg::GjkResult validGjk = pg::distance(validSupport, 1e-12);

    pg::GjkResult nanNormalSeparated{pg::GjkState::separated, 2.0, 1.5, {kNaN, 0, 0}, {{1, 0, 0}}, 1};
    expectInvalidArgument([&]() { (void)pg::penetration(validSupport, nanNormalSeparated, 1e-8); },
                          "EPA NaN normal separated");

    pg::GjkResult infNormal{pg::GjkState::nearOrIntersecting, 0.0, 0.0, {0, kPosInf, 0}, {{0, 0, 0}}, 1};
    expectInvalidArgument([&]() { (void)pg::penetration(validSupport, infNormal, 1e-8); },
                          "EPA +Inf normal");

    pg::GjkResult oversizedSimplex = validGjk;
    oversizedSimplex.simplex = {{0, 0, 0}, {1, 0, 0}, {0, 1, 0}, {0, 0, 1}, {-1, -1, -1}};
    expectInvalidArgument([&]() { (void)pg::penetration(validSupport, oversizedSimplex, 1e-8); },
                          "EPA simplex size > 4");

    pg::GjkResult emptySimplex{pg::GjkState::nearOrIntersecting, 0.0, 0.0, {}, {}, 1};
    pg::EpaResult fromEmpty = pg::penetration(validSupport, emptySimplex, 1e-8);
    require(fromEmpty.state == pg::EpaState::converged, "EPA valid 0-vertex simplex must still converge");

    pg::EpaResult fromValid = pg::penetration(validSupport, validGjk, 1e-8);
    require(fromValid.state == pg::EpaState::converged, "EPA valid 1..4-vertex simplex must converge");
}

}  // namespace

int main() {
    checkInvalidBoundsRejected();
    checkInvalidSweepsRejected();
    checkEmptySceneBehavior();
    checkDegenerateAndStaticQueries();
    checkExtremeFiniteBoundsAndEquivalence();
    checkVecOverflowSafeNormAndUnit();
    checkLargeScaleBvhAndExtremeEntryTime();
    checkFirstContactVelocityOverflow();
    checkEpaEntryInvariants();
    std::cout << "BVH_BOUNDARY_OK\n";
    return 0;
}
