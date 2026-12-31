// 【模块职责】校验 C++ ShallowWater 网格间距下限、面积有限性、维度溢出与干湿动量边界契约。
// 【上游入口与下游输出】直接包含 shallow_water.hpp 并在独立测试进程中断言异常与合法边界行为。
// 【线程模型与不变量】单线程隔离测试，验证编译期 ABI static_assert 与运行期参数拒绝契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖边界回归，不放宽任何既有校验断言。

#include "shallow_water.hpp"

#include <cmath>
#include <iostream>
#include <limits>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

using phase10::fluid::ShallowWater;

int g_assertions = 0;

void check(bool condition, const char* label) {
    g_assertions++;
    if (!condition) {
        throw std::runtime_error(std::string("Assertion failed: ") + label);
    }
}

template <typename Fn>
void expectInvalidArgument(Fn&& action, const char* label) {
    g_assertions++;
    try {
        action();
    } catch (const std::invalid_argument&) {
        return;
    }
    throw std::runtime_error(std::string("Expected std::invalid_argument: ") + label);
}

void testSpacingHelper() {
    check(ShallowWater::MIN_CELL_SPACING == 1e-3, "MIN_CELL_SPACING equals 1e-3");
    check(!ShallowWater::isValidCellSpacing(5e-4, 0.5), "reject dx=5e-4");
    check(!ShallowWater::isValidCellSpacing(0.5, 5e-4), "reject dy=5e-4");
    check(!ShallowWater::isValidCellSpacing(1e-200, 1e-200), "reject dx=dy=1e-200");
    check(!ShallowWater::isValidCellSpacing(1e200, 1e200), "reject dx=dy=1e200 overflow");
    check(!ShallowWater::isValidCellSpacing(std::numeric_limits<double>::quiet_NaN(), 1.0),
            "reject dx=NaN");
    check(!ShallowWater::isValidCellSpacing(std::numeric_limits<double>::infinity(), 1.0),
            "reject dx=+Inf");
    check(!ShallowWater::isValidCellSpacing(0.0, 1.0), "reject dx=0.0");
    check(!ShallowWater::isValidCellSpacing(-1.0, 1.0), "reject dx=-1.0");
    check(ShallowWater::isValidCellSpacing(1e-3, 1e-3), "accept dx=dy=1e-3");
    check(ShallowWater::isValidCellSpacing(1e-3, 1e308), "accept dx=1e-3, dy=1e308");
}

void testConstructorRejections() {
    const std::vector<double> bed(4, 0.0);
    expectInvalidArgument([&]() { ShallowWater(2, 2, 5e-4, 0.5, bed); }, "dx=5e-4");
    expectInvalidArgument([&]() { ShallowWater(2, 2, 0.5, 5e-4, bed); }, "dy=5e-4");
    expectInvalidArgument([&]() { ShallowWater(2, 2, 1e-200, 1e-200, bed); }, "dx=dy=1e-200");
    expectInvalidArgument([&]() { ShallowWater(2, 2, 1e200, 1e200, bed); }, "dx=dy=1e200");
    expectInvalidArgument(
            [&]() { ShallowWater(2, 2, std::numeric_limits<double>::quiet_NaN(), 1.0, bed); },
            "dx=NaN");
    expectInvalidArgument(
            [&]() { ShallowWater(2, 2, std::numeric_limits<double>::infinity(), 1.0, bed); },
            "dx=+Inf");
    expectInvalidArgument([&]() { ShallowWater(2, 2, 0.0, 1.0, bed); }, "dx=0.0");
    expectInvalidArgument([&]() { ShallowWater(2, 2, -1.0, 1.0, bed); }, "dx=-1.0");
    expectInvalidArgument([&]() { ShallowWater(0, 2, 0.5, 0.5, bed); }, "width=0");
    expectInvalidArgument(
            [&]() { ShallowWater(std::numeric_limits<int>::max(), 2, 0.5, 0.5, bed); },
            "width=INT_MAX, height=2");
}

void testSetCellRejections() {
    const std::vector<double> bed(4, 0.0);
    ShallowWater water(2, 2, 0.5, 0.5, bed);
    expectInvalidArgument([&]() { water.setCell(0, 0, -0.1, 0.0, 0.0); }, "negative depth");
    expectInvalidArgument([&]() { water.setCell(0, 0, 0.0, 0.1, 0.0); }, "dry zero depth qx!=0");
    expectInvalidArgument([&]() { water.setCell(0, 0, 1e-10, 0.0, 0.1); }, "dry tol depth qy!=0");
}

void testValidBoundaries() {
    const std::vector<double> bed(4, 0.0);

    ShallowWater minPatch(2, 2, 1e-3, 1e-3, bed);
    minPatch.initializeLake(0.5);
    double minVolume = minPatch.volume();
    check(std::isfinite(minVolume) && minVolume > 0.0, "dx=dy=1e-3 volume finite positive");
    double minWork = minPatch.impulse(0, 0, 1e-6, 0.0);
    check(std::isfinite(minWork) && minWork > 0.0, "dx=dy=1e-3 impulse finite positive");
    double minDt = minPatch.step(1e-4);
    check(std::isfinite(minDt) && minDt > 0.0, "dx=dy=1e-3 step finite positive");

    ShallowWater widePatch(2, 2, 1e-3, 1e308, bed);
    widePatch.initializeLake(0.5);
    double wideVolume = widePatch.volume();
    check(std::isfinite(wideVolume) && wideVolume > 0.0, "dx=1e-3, dy=1e308 volume finite positive");
}

} // namespace

int main() {
    testSpacingHelper();
    testConstructorRejections();
    testSetCellRejections();
    testValidBoundaries();
    std::cout << "shallow_water boundary_test PASS assertions=" << g_assertions << '\n';
    return 0;
}
