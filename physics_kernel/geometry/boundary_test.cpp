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

void checkOrient3ScalingAndMixedScale() {
    const double scales[] = {1.0, 1e120, 1e-120, 1e160};
    for (double s : scales) {
        pg::Vec a{0, 0, 0};
        pg::Vec b{s, 0, 0};
        pg::Vec c{0, s, 0};
        pg::Vec pos{0, 0, s};
        pg::Vec neg{0, 0, -s};
        pg::Vec coplanar{0.5 * s, 0.5 * s, 0};
        require(pg::orient3(a, b, c, pos) == 1, "orient3 positive at scale");
        require(pg::orient3(a, b, c, neg) == -1, "orient3 negative at scale");
        require(pg::orient3(a, b, c, coplanar) == 0, "orient3 coplanar at scale");
    }
    require(pg::orient3({}, {}, {}, {}) == 0, "orient3 all-zero must return 0");

    // 极端混尺度冷路径（触发 BigInt 精确展开）
    require(pg::orient3({0, 0, 0}, {1e150, 0, 0}, {0, 1e-150, 0}, {0, 0, 1e-150}) == 1,
            "orient3 mixed-scale 1e150/1e-150 positive");
    require(pg::orient3({0, 0, 0}, {1e150, 0, 0}, {0, 1e-150, 0}, {0, 0, -1e-150}) == -1,
            "orient3 mixed-scale 1e150/1e-150 negative");
    require(pg::orient3({0, 0, 0}, {1e200, 0, 0}, {0, 1e-200, 0}, {0, 0, 1e-200}) == 1,
            "orient3 mixed-scale 1e200/1e-200 positive");
    require(pg::orient3({0, 0, 0}, {1e200, 0, 0}, {0, 1e-200, 0}, {1e200, 1e-200, 0}) == 0,
            "orient3 mixed-scale coplanar");

    // 非有限输入仍须抛出 std::invalid_argument
    expectInvalidArgument([] { (void)pg::orient3({kNaN, 0, 0}, {1, 0, 0}, {0, 1, 0}, {0, 0, 1}); },
                          "orient3 NaN");
    expectInvalidArgument([] { (void)pg::orient3({0, 0, 0}, {kPosInf, 0, 0}, {0, 1, 0}, {0, 0, 1}); },
                          "orient3 +Inf");
    expectInvalidArgument([] { (void)pg::orient3({0, 0, 0}, {1, 0, 0}, {0, kNegInf, 0}, {0, 0, 1}); },
                          "orient3 -Inf");
}

void checkExtremeScaleGjkAndEpa() {
    // 1e160 分离与重叠 GJK
    pg::Shape smallLargeBox = pg::Shape::box({1e155, 1e155, 1e155});
    pg::Motion sepA{smallLargeBox, {0, 0, 0}};
    pg::Motion sepB{smallLargeBox, {1e160, 0, 0}};
    pg::GjkResult sepLarge = pg::distance(pg::difference(sepA, sepB, 0), 4e-13);
    require(sepLarge.state == pg::GjkState::separated, "GJK 1e160 separated state");
    require(std::isfinite(sepLarge.distance) && std::abs(sepLarge.distance - 9.9998e159) <= 1e147,
            "GJK 1e160 separated distance");

    pg::Shape hugeBox = pg::Shape::box({1e160, 1e160, 1e160});
    pg::Motion ovA{hugeBox, {0, 0, 0}};
    pg::Motion ovB{hugeBox, {0.5e160, 0, 0}};
    pg::GjkResult ovLarge = pg::distance(pg::difference(ovA, ovB, 0), 4e-13);
    require(ovLarge.state == pg::GjkState::nearOrIntersecting, "GJK 1e160 overlapping state");

    // 1e-170 分离 GJK
    pg::Shape tinyBox = pg::Shape::box({1e-175, 1e-175, 1e-175});
    pg::Motion tinyA{tinyBox, {0, 0, 0}};
    pg::Motion tinyB{tinyBox, {1e-170, 0, 0}};
    pg::GjkResult sepTiny = pg::distance(pg::difference(tinyA, tinyB, 0), 1e-180);
    require(sepTiny.state == pg::GjkState::separated, "GJK 1e-170 separated state");
    require(std::isfinite(sepTiny.distance) && std::abs(sepTiny.distance - 9.9998e-171) <= 1e-182,
            "GJK 1e-170 separated distance");

    // 1e120 重叠 EPA 与 interiorMargin
    double marginLarge = pg::interiorMargin({1e120, 1e120, 1e120}, {-1e120, -1e120, 1e120},
                                            {-1e120, 1e120, -1e120}, {1e120, -1e120, -1e120});
    double marginTiny = pg::interiorMargin({1e-120, 1e-120, 1e-120}, {-1e-120, -1e-120, 1e-120},
                                           {-1e-120, 1e-120, -1e-120}, {1e-120, -1e-120, -1e-120});
    require(std::abs(marginLarge - 0.25) < 1e-12 && std::abs(marginTiny - 0.25) < 1e-12,
            "interiorMargin scaled symmetry");

    pg::Shape box120 = pg::Shape::box({1e120, 1e120, 1e120});
    pg::Motion epaA{box120, {0, 0, 0}};
    pg::Motion epaB{box120, {0.5e120, 0, 0}};
    pg::Support epaSup = pg::difference(epaA, epaB, 0);
    pg::GjkResult epaGjk = pg::distance(epaSup, 4e-13);
    require(epaGjk.state == pg::GjkState::nearOrIntersecting, "GJK 1e120 overlap state");
    pg::EpaResult epaRes = pg::penetration(epaSup, epaGjk, 5e-8);
    require(epaRes.state == pg::EpaState::converged, "EPA 1e120 converged");
    require(std::isfinite(epaRes.lowerDepth) && std::abs(epaRes.lowerDepth - 1.5e120) <= 1e108,
            "EPA 1e120 penetration depth");
    require(std::abs(epaRes.normal.x - 1.0) < 1e-9 && std::abs(epaRes.normal.y) < 1e-9
            && std::abs(epaRes.normal.z) < 1e-9, "EPA 1e120 normal");
    require(epaRes.vertexCount - epaRes.edgeCount + epaRes.faceCount == 2, "EPA 1e120 Euler invariant");

    // 普通尺度回归不变量
    pg::Shape unitBox = pg::Shape::box({1, 1, 1});
    pg::Support unitSup = pg::difference(pg::Motion{unitBox, {}}, pg::Motion{unitBox, {0.5, 0, 0}}, 0);
    pg::GjkResult unitGjk = pg::distance(unitSup, 4e-13);
    pg::EpaResult unitEpa = pg::penetration(unitSup, unitGjk, 5e-8);
    require(unitEpa.state == pg::EpaState::converged && std::abs(unitEpa.lowerDepth - 1.5) < 1e-7,
            "ordinary scale EPA depth regression");
}

}  // namespace

int main() {
    checkInvalidBoundsRejected();
    checkInvalidSweepsRejected();
    checkEmptySceneBehavior();
    checkDegenerateAndStaticQueries();
    checkExtremeFiniteBoundsAndEquivalence();
    checkOrient3ScalingAndMixedScale();
    checkExtremeScaleGjkAndEpa();
    std::cout << "BVH_BOUNDARY_OK\n";
    return 0;
}
