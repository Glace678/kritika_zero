// 【模块职责】覆盖 physics_kernel/geometry 的 GEO-01~GEO-08 边界、ABI 与退化回归。
// 【上游入口与下游输出】直接调用 geometry/orient3/epa 公开接口并验证异常与返回值契约。
// 【线程模型与不变量】单线程确定性断言；在 ASan/UBSan 与 -Werror 下零告警通过。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增前置校验或 ABI 布局变更须同步扩展本测试。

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
constexpr double kInf = std::numeric_limits<double>::infinity();
constexpr double kNegInf = -std::numeric_limits<double>::infinity();

void require(bool condition, const std::string& message) {
    if (!condition) {
        throw std::runtime_error("Assertion failed: " + message);
    }
}

template <typename Fn>
void requireInvalidArgument(Fn&& fn, const std::string& label) {
    bool threw = false;
    try {
        fn();
    } catch (const std::invalid_argument&) {
        threw = true;
    }
    require(threw, label + " must throw std::invalid_argument");
}

void testGeo01ShapeFactories() {
    requireInvalidArgument([] { pg::Shape::box({kNaN, 1, 1}); }, "GEO-01 box NaN");
    requireInvalidArgument([] { pg::Shape::box({1, kInf, 1}); }, "GEO-01 box +Inf");
    requireInvalidArgument([] { pg::Shape::box({1, 1, kNegInf}); }, "GEO-01 box -Inf");
    requireInvalidArgument([] { pg::Shape::box({-1e-9, 0, 0}); }, "GEO-01 box negative");

    requireInvalidArgument([] { pg::Shape::capsule({kNaN, 0, 0}, {0, 0, 0}, 0.5); }, "GEO-01 capsule start NaN");
    requireInvalidArgument([] { pg::Shape::capsule({0, 0, 0}, {0, kInf, 0}, 0.5); }, "GEO-01 capsule end Inf");
    requireInvalidArgument([] { pg::Shape::capsule({0, 0, 0}, {1, 0, 0}, kNaN); }, "GEO-01 capsule radius NaN");
    requireInvalidArgument([] { pg::Shape::capsule({0, 0, 0}, {1, 0, 0}, -0.1); }, "GEO-01 capsule radius < 0");

    requireInvalidArgument([] { pg::Shape::hull({}); }, "GEO-01 empty hull");
    requireInvalidArgument([] { pg::Shape::hull({{0, 0, 0}, {kNaN, 1, 2}}); }, "GEO-01 hull NaN vertex");
    requireInvalidArgument([] { pg::Shape::hull({{0, 0, 0}, {0, kNegInf, 0}}); }, "GEO-01 hull -Inf vertex");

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
    requireInvalidArgument([&] { emptyHull.support({1, 0, 0}); }, "GEO-02 empty hull support");

    pg::Shape unitBox = pg::Shape::box({1, 1, 1});
    requireInvalidArgument([&] { unitBox.support({kNaN, 0, 0}); }, "GEO-02 box non-finite direction");
    requireInvalidArgument([&] { unitBox.support({0, kInf, 0}); }, "GEO-02 box +Inf direction");
}

void testGeo03Orient3() {
    pg::Vec a{0, 0, 0};
    pg::Vec b{1, 0, 0};
    pg::Vec c{0, 1, 0};
    pg::Vec coplanar{0.5, 0.5, 0};
    pg::Vec above{0, 0, 1};
    pg::Vec below{0, 0, -1};

    requireInvalidArgument([&] { pg::orient3({kNaN, 0, 0}, b, c, above); }, "GEO-03 anchor NaN");
    requireInvalidArgument([&] { pg::orient3(a, {kInf, 0, 0}, c, above); }, "GEO-03 second +Inf");
    requireInvalidArgument([&] { pg::orient3(a, b, {0, kNegInf, 0}, above); }, "GEO-03 third -Inf");
    requireInvalidArgument([&] { pg::orient3(a, b, c, {0, 0, kNaN}); }, "GEO-03 probe NaN");

    // 合法共面四点仍须精确返回 0
    require(pg::orient3(a, b, c, coplanar) == 0, "GEO-03 finite coplanar points must return 0");
    require(pg::orient3(a, b, c, above) == 1, "GEO-03 positive orientation");
    require(pg::orient3(a, b, c, below) == -1, "GEO-03 negative orientation");
}

void testGeo04DistanceGuards() {
    pg::Support nullSupport;
    requireInvalidArgument([&] { pg::distance(nullSupport, 1e-9); }, "GEO-04 null support");

    pg::Support nanSupport = [](pg::Vec) { return pg::Vec{kNaN, 0, 0}; };
    requireInvalidArgument([&] { pg::distance(nanSupport, 1e-9); }, "GEO-04 NaN support output");

    int calls = 0;
    pg::Support secondCallInf = [&calls](pg::Vec) {
        calls++;
        if (calls == 1) {
            return pg::Vec{2, 0, 0};
        }
        return pg::Vec{kInf, 0, 0};
    };
    requireInvalidArgument([&] { pg::distance(secondCallInf, 1e-9); }, "GEO-04 later Inf support output");
}

void testGeo05FirstContactMotionGuards() {
    pg::Shape unitBox = pg::Shape::box({1, 1, 1});
    pg::Motion valid{unitBox, {0, 0, 0}};
    pg::Motion target{unitBox, {5, 0, 0}};

    pg::Motion badOrigin{unitBox, {kNaN, 0, 0}};
    pg::Motion badVelocity{unitBox, {0, 0, 0}, {0, kInf, 0}};
    pg::Motion badAxis{unitBox, {0, 0, 0}, {0, 0, 0}, {0, 0, kNegInf}};
    pg::Motion badAngle{unitBox, {0, 0, 0}, {0, 0, 0}, pg::axisX, kNaN, 0};
    pg::Motion badAngular{unitBox, {0, 0, 0}, {0, 0, 0}, pg::axisX, 0, kInf};

    requireInvalidArgument([&] { pg::firstContact(badOrigin, target, 1, 1e-6, 1e-9); }, "GEO-05 bad origin");
    requireInvalidArgument([&] { pg::firstContact(valid, badVelocity, 1, 1e-6, 1e-9); }, "GEO-05 bad velocity");
    requireInvalidArgument([&] { pg::firstContact(badAxis, target, 1, 1e-6, 1e-9); }, "GEO-05 bad axis");
    requireInvalidArgument([&] { pg::firstContact(badAngle, target, 1, 1e-6, 1e-9); }, "GEO-05 bad angle");
    requireInvalidArgument([&] { pg::firstContact(valid, badAngular, 1, 1e-6, 1e-9); }, "GEO-05 bad angularSpeed");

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
    requireInvalidArgument([&] { pg::penetration(nullSupport, validGjk, 1e-8); }, "GEO-06 null support");

    pg::GjkResult nanBound = validGjk;
    nanBound.lowerBound = kNaN;
    requireInvalidArgument([&] { pg::penetration(validSupport, nanBound, 1e-8); }, "GEO-06 NaN lowerBound");

    pg::GjkResult infSimplex = validGjk;
    infSimplex.simplex = {{kInf, 0, 0}};
    requireInvalidArgument([&] { pg::penetration(validSupport, infSimplex, 1e-8); }, "GEO-06 Inf simplex");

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
    require(!pg::isFinite({0, kInf, 0}), "GEO-08 +Inf y");
    require(!pg::isFinite({0, 0, kNegInf}), "GEO-08 -Inf z");
}

}  // namespace

int main() {
    testGeo01ShapeFactories();
    testGeo02ShapeSupport();
    testGeo03Orient3();
    testGeo04DistanceGuards();
    testGeo05FirstContactMotionGuards();
    testGeo06EpaGuardsAndDegenerateSeed();
    testGeo07AbiLayoutContracts();
    testGeo08IsFiniteHelper();
    std::cout << "physics_kernel/geometry boundary_test passed (GEO-01..GEO-08)\n";
    return 0;
}
