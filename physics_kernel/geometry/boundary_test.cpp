// 【职责】验证游戏几何查询、BVH、形状与 ABI 的边界；不运行渲染器或原版客户端。
// 【输入输出】使用固定场景与 sweep，保留 BVH_BOUNDARY_OK 成功标识。
// 【不变量】退化几何、线性/BVH 等价与 GEO-01 至 GEO-08 均执行；不改变数值求解器。
// 【验证】将此入口与 geometry.cpp、orient3.cpp、epa.cpp、bvh.cpp 一起编译运行。
#include "geometry.hpp"

#include <cmath>
#include <iostream>
#include <limits>
#include <stdexcept>
#include <string>
#include <type_traits>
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

void testGeo01ShapeFactories() {
    expectInvalidArgument([] { pg::Shape::box({kNaN, 1, 1}); }, "GEO-01 box NaN");
    expectInvalidArgument([] { pg::Shape::box({1, kPosInf, 1}); }, "GEO-01 box +Inf");
    expectInvalidArgument([] { pg::Shape::box({1, 1, kNegInf}); }, "GEO-01 box -Inf");
    expectInvalidArgument([] { pg::Shape::box({-1e-9, 0, 0}); }, "GEO-01 box negative");

    expectInvalidArgument([] { pg::Shape::capsule({kNaN, 0, 0}, {0, 0, 0}, 0.5); }, "GEO-01 capsule start NaN");
    expectInvalidArgument([] { pg::Shape::capsule({0, 0, 0}, {0, kPosInf, 0}, 0.5); }, "GEO-01 capsule end Inf");
    expectInvalidArgument([] { pg::Shape::capsule({0, 0, 0}, {1, 0, 0}, kNaN); }, "GEO-01 capsule radius NaN");
    expectInvalidArgument([] { pg::Shape::capsule({0, 0, 0}, {1, 0, 0}, -0.1); }, "GEO-01 capsule radius < 0");

    expectInvalidArgument([] { pg::Shape::hull({}); }, "GEO-01 empty hull");
    expectInvalidArgument([] { pg::Shape::hull({{0, 0, 0}, {kNaN, 1, 2}}); }, "GEO-01 hull NaN vertex");
    expectInvalidArgument([] { pg::Shape::hull({{0, 0, 0}, {0, kNegInf, 0}}); }, "GEO-01 hull -Inf vertex");

    // 合法退化有限形状须继续放行
    pg::Shape zeroBox = pg::Shape::box({0, 0, 0});
    pg::Vec boxSupport = zeroBox.support({1, -1, 0});
    require(boxSupport.x == 0 && boxSupport.y == 0 && boxSupport.z == 0, "GEO-01 zero box support");

    pg::Shape pointCapsule = pg::Shape::capsule({2, -3, 4}, {2, -3, 4}, 0);
    pg::Vec capSupport = pointCapsule.support({1, 0, 0});
    require(capSupport.x == 2 && capSupport.y == -3 && capSupport.z == 4, "GEO-01 degenerate capsule support");
}

void testGeo02ShapeSupport() {
    pg::Shape emptyHull{pg::Shape::Kind::hull, {}, {}, 0, {}};
    expectInvalidArgument([&] { emptyHull.support({1, 0, 0}); }, "GEO-02 empty hull support");

    pg::Shape unitBox = pg::Shape::box({1, 1, 1});
    expectInvalidArgument([&] { unitBox.support({kNaN, 0, 0}); }, "GEO-02 box non-finite direction");
    expectInvalidArgument([&] { unitBox.support({0, kPosInf, 0}); }, "GEO-02 box +Inf direction");
}

void testGeo03Orient3() {
    pg::Vec a{0, 0, 0};
    pg::Vec b{1, 0, 0};
    pg::Vec c{0, 1, 0};
    pg::Vec coplanar{0.5, 0.5, 0};
    pg::Vec above{0, 0, 1};
    pg::Vec below{0, 0, -1};

    expectInvalidArgument([&] { pg::orient3({kNaN, 0, 0}, b, c, above); }, "GEO-03 anchor NaN");
    expectInvalidArgument([&] { pg::orient3(a, {kPosInf, 0, 0}, c, above); }, "GEO-03 second +Inf");
    expectInvalidArgument([&] { pg::orient3(a, b, {0, kNegInf, 0}, above); }, "GEO-03 third -Inf");
    expectInvalidArgument([&] { pg::orient3(a, b, c, {0, 0, kNaN}); }, "GEO-03 probe NaN");

    // 合法共面四点仍须精确返回 0
    require(pg::orient3(a, b, c, coplanar) == 0, "GEO-03 finite coplanar points must return 0");
    require(pg::orient3(a, b, c, above) == 1, "GEO-03 positive orientation");
    require(pg::orient3(a, b, c, below) == -1, "GEO-03 negative orientation");
}

void testGeo04DistanceGuards() {
    pg::Support nullSupport;
    expectInvalidArgument([&] { pg::distance(nullSupport, 1e-9); }, "GEO-04 null support");

    pg::Support nanSupport = [](pg::Vec) { return pg::Vec{kNaN, 0, 0}; };
    expectInvalidArgument([&] { pg::distance(nanSupport, 1e-9); }, "GEO-04 NaN support output");

    int calls = 0;
    pg::Support secondCallInf = [&calls](pg::Vec) {
        calls++;
        if (calls == 1) {
            return pg::Vec{2, 0, 0};
        }
        return pg::Vec{kPosInf, 0, 0};
    };
    expectInvalidArgument([&] { pg::distance(secondCallInf, 1e-9); }, "GEO-04 later Inf support output");
}

void testGeo05FirstContactMotionGuards() {
    pg::Shape unitBox = pg::Shape::box({1, 1, 1});
    pg::Motion valid{unitBox, {0, 0, 0}};
    pg::Motion target{unitBox, {5, 0, 0}};

    pg::Motion badOrigin{unitBox, {kNaN, 0, 0}};
    pg::Motion badVelocity{unitBox, {0, 0, 0}, {0, kPosInf, 0}};
    pg::Motion badAxis{unitBox, {0, 0, 0}, {0, 0, 0}, {0, 0, kNegInf}};
    pg::Motion badAngle{unitBox, {0, 0, 0}, {0, 0, 0}, pg::axisX, kNaN, 0};
    pg::Motion badAngular{unitBox, {0, 0, 0}, {0, 0, 0}, pg::axisX, 0, kPosInf};

    expectInvalidArgument([&] { pg::firstContact(badOrigin, target, 1, 1e-6, 1e-9); }, "GEO-05 bad origin");
    expectInvalidArgument([&] { pg::firstContact(valid, badVelocity, 1, 1e-6, 1e-9); }, "GEO-05 bad velocity");
    expectInvalidArgument([&] { pg::firstContact(badAxis, target, 1, 1e-6, 1e-9); }, "GEO-05 bad axis");
    expectInvalidArgument([&] { pg::firstContact(badAngle, target, 1, 1e-6, 1e-9); }, "GEO-05 bad angle");
    expectInvalidArgument([&] { pg::firstContact(valid, badAngular, 1, 1e-6, 1e-9); }, "GEO-05 bad angularSpeed");

    // angle == 0 && angularSpeed == 0 且 axis 为零向量时保持既有放行行为
    pg::Motion zeroAxisStatic{unitBox, {0, 0, 0}, {0, 0, 0}, {0, 0, 0}, 0, 0};
    pg::CcdResult ccd = pg::firstContact(zeroAxisStatic, target, 1, 1e-6, 1e-9);
    require(ccd.state == pg::CcdState::clear, "GEO-05 zero-axis static motion must remain clear");
}

void testGeo06EpaGuardsAndDegenerateSeed() {
    pg::Shape unitBox = pg::Shape::box({1, 1, 1});
    pg::Motion m1{unitBox, {0, 0, 0}};
    pg::Motion m2{unitBox, {0.5, 0, 0}};
    pg::Support validSupport = pg::difference(m1, m2, 0);
    pg::GjkResult validGjk = pg::distance(validSupport, 1e-12);

    pg::Support nullSupport;
    expectInvalidArgument([&] { pg::penetration(nullSupport, validGjk, 1e-8); }, "GEO-06 null support");

    pg::GjkResult nanBound = validGjk;
    nanBound.lowerBound = kNaN;
    expectInvalidArgument([&] { pg::penetration(validSupport, nanBound, 1e-8); }, "GEO-06 NaN lowerBound");

    pg::GjkResult infSimplex = validGjk;
    infSimplex.simplex = {{kPosInf, 0, 0}};
    expectInvalidArgument([&] { pg::penetration(validSupport, infSimplex, 1e-8); }, "GEO-06 Inf simplex");

    // 退化共面/单点支持函数无法构造包含原点的内部四面体，须安全返回 noInteriorSeed 而非 bad_optional_access
    pg::Support pointSupport = [](pg::Vec) { return pg::Vec{0, 0, 0}; };
    pg::GjkResult zeroGjk{pg::GjkState::nearOrIntersecting, 0, 0, {}, {{0, 0, 0}}, 1};
    pg::EpaResult degenerate = pg::penetration(pointSupport, zeroGjk, 1e-8);
    require(degenerate.state == pg::EpaState::noInteriorSeed, "GEO-06 degenerate seed returns noInteriorSeed");

    // 正常重叠场景应收敛且满足欧拉公式 V - E + F == 2
    pg::EpaResult normal = pg::penetration(validSupport, validGjk, 1e-8);
    require(normal.state == pg::EpaState::converged, "GEO-06 normal overlap must converge");
    require(normal.vertexCount - normal.edgeCount + normal.faceCount == 2, "GEO-06 Euler invariant");
}

void testGeo07AbiLayoutContracts() {
    require(std::numeric_limits<double>::is_iec559 && sizeof(double) == 8, "GEO-07 IEEE-754 binary64");
    require(sizeof(pg::Vec) == 24 && alignof(pg::Vec) == 8, "GEO-07 Vec layout");
    require(sizeof(pg::Bounds) == 48 && alignof(pg::Bounds) == 8, "GEO-07 Bounds layout");
    require(sizeof(pg::Sweep) == 80 && alignof(pg::Sweep) == 8, "GEO-07 Sweep layout");
    require(std::is_standard_layout_v<pg::Hit> && std::is_trivially_copyable_v<pg::Hit>, "GEO-07 Hit ABI");
}

void testGeo08IsFiniteHelper() {
    require(pg::isFinite({0, -0.0, 1e100}), "GEO-08 finite vector");
    require(!pg::isFinite({kNaN, 0, 0}), "GEO-08 NaN x");
    require(!pg::isFinite({0, kPosInf, 0}), "GEO-08 +Inf y");
    require(!pg::isFinite({0, 0, kNegInf}), "GEO-08 -Inf z");
}

}  // namespace

int main() {
    checkInvalidBoundsRejected();
    checkInvalidSweepsRejected();
    checkEmptySceneBehavior();
    checkDegenerateAndStaticQueries();
    checkExtremeFiniteBoundsAndEquivalence();
    testGeo01ShapeFactories();
    testGeo02ShapeSupport();
    testGeo03Orient3();
    testGeo04DistanceGuards();
    testGeo05FirstContactMotionGuards();
    testGeo06EpaGuardsAndDegenerateSeed();
    testGeo07AbiLayoutContracts();
    testGeo08IsFiniteHelper();
    std::cout << "BVH_BOUNDARY_OK\n";
    return 0;
}
