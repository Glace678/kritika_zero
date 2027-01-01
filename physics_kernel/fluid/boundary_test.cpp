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
    water.setCell(0, 0, 1e-10, 0.0, 0.0);
    water.setCell(0, 1, 0.0, 0.0, 0.0);
    water.setCell(1, 0, 0.5, 1.0, -0.5);
    expectInvalidArgument([&]() { water.setCell(1, 0, 1e-5, 1e305, 0.0); }, "thin water extreme qx");
    expectInvalidArgument([&]() { water.setCell(1, 0, 1e-5, 0.0, 1e305); }, "thin water extreme qy");
    expectInvalidArgument([&]() { water.setCell(1, 0, 1e-5, 1e200, 0.0); }, "thin water kinetic overflow");
    ShallowWater::Cell preserved = water.cell(1, 0);
    check(preserved.depth == 0.5 && preserved.qx == 1.0 && preserved.qy == -0.5,
            "rejected setCell preserves prior cell state");
}

void testImpulseAndDissipateBoundaries() {
    const std::vector<double> bed(4, 0.0);
    ShallowWater thin(2, 2, 0.5, 0.5, bed);
    thin.setCell(0, 0, 1e-5, 0.0, 0.0);
    expectInvalidArgument([&]() { thin.impulse(0, 0, 1e305, 0.0); }, "impulse thin water velocity overflow");
    expectInvalidArgument([&]() { thin.impulse(0, 0, 1e200, 0.0); }, "impulse thin water kinetic overflow");
    ShallowWater::Cell afterReject = thin.cell(0, 0);
    check(afterReject.qx == 0.0 && afterReject.qy == 0.0, "rejected impulse preserves momentum");

    ShallowWater high(2, 2, 0.5, 0.5, bed);
    high.setCell(0, 0, 1e100, 1e160, 0.0);
    double initialEnergy = high.energy(0.0);
    check(std::isfinite(initialEnergy) && initialEnergy > 0.0, "high momentum energy finite positive");
    double work = high.impulse(0, 0, 1e155, 0.0);
    check(std::isfinite(work) && work > 0.0, "high momentum impulse finite positive");
    double lost = high.dissipate(1.0, 0.5);
    check(std::isfinite(lost) && lost > 0.0, "high momentum dissipate finite positive");
    std::cout << "shallow_water high_momentum energy=" << std::hexfloat << initialEnergy
              << " impulse=" << work << " dissipate=" << lost << std::defaultfloat << '\n';

    ShallowWater::Cell beforeNoop = high.cell(0, 0);
    double zeroDragLost = high.dissipate(0.0, 1.0);
    check(zeroDragLost == 0.0, "dissipate factor==1 returns 0");
    ShallowWater::Cell afterNoop = high.cell(0, 0);
    check(afterNoop.qx == beforeNoop.qx && afterNoop.qy == beforeNoop.qy,
            "dissipate factor==1 preserves momentum");

    double extremeDragLost = high.dissipate(1e10, 1.0);
    check(std::isfinite(extremeDragLost) && extremeDragLost > 0.0,
            "dissipate factor==0 returns finite energy");
    ShallowWater::Cell afterStop = high.cell(0, 0);
    check(afterStop.qx == 0.0 && afterStop.qy == 0.0, "dissipate factor==0 zeroes momentum cleanly");

    ShallowWater hugeDepth(2, 2, 2.0, 2.0, bed);
    hugeDepth.setCell(0, 0, 1e200, 0.0, 0.0);
    double clampedEnergy = hugeDepth.energy(0.0);
    check(std::isfinite(clampedEnergy) && clampedEnergy == std::numeric_limits<double>::max(),
            "overflowing energy clamps to max finite double");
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
    testImpulseAndDissipateBoundaries();
    testValidBoundaries();
    std::cout << "shallow_water boundary_test PASS assertions=" << g_assertions << '\n';
    return 0;
}
