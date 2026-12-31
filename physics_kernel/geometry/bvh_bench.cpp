#include "geometry.hpp"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <ctime>
#include <iomanip>
#include <iostream>
#include <stdexcept>
#include <string_view>
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif

namespace pg = phase10::geometry;
using Clock = std::chrono::steady_clock;
namespace {

constexpr int queryCount = 768;
constexpr int rounds = 5;

struct Workload {
    std::vector<pg::Bounds> bounds;
    std::vector<pg::Sweep> sweeps;
};

double jitter(int index, int axis) {
    std::int64_t value = (index * 48271LL + axis * 6973LL + 113) % 1009;
    return value / 4000.0;
}

pg::Sweep makeLocalQuery(const pg::Bounds& target, int index) {
    pg::Vec center = target.min + pg::Vec{.5, .5, .5};
    pg::Vec halfExtent;
    if ((index & 1) != 0) {
        halfExtent = {.18, .21, .16};
    }
    switch (index % 5) {
        case 0:
            return {center + pg::Vec{0, 0, -1.7}, {0, 0, 1}, halfExtent, 3};
        case 1:
            return {center + pg::Vec{-1.7, 0, 0}, pg::axisX, halfExtent, 3};
        case 2:
            return {center + pg::Vec{-.2, -.3, -1.7}, {.15, .2, 1}, halfExtent, 3};
        case 3:
            return {center + pg::Vec{-1.7, 1.4, 0}, pg::axisX, halfExtent, 3};
        default:
            return {center + pg::Vec{0, -1.7, 0}, {0, 1, 0}, halfExtent, .7};
    }
}

pg::Sweep makeQuery(const pg::Bounds& target, int index) {
    pg::Vec center = target.min + pg::Vec{.5, .5, .5};
    pg::Vec halfExtent;
    if ((index & 1) != 0) {
        halfExtent = {.18, .21, .16};
    }
    switch (index % 5) {
        case 0:
            return {{center.x, center.y, -3}, {0, 0, 1}, halfExtent, 120};
        case 1:
            return {{-3, center.y, center.z}, pg::axisX, halfExtent, 120};
        case 2:
            return {{center.x, center.y, -3}, {.15, .2, 1}, halfExtent, 70};
        case 3:
            return {{-3, center.y + 1.3, center.z}, pg::axisX, halfExtent, 120};
        default:
            return {{center.x, -3, center.z}, {0, 1, 0}, halfExtent, 4};
    }
}

Workload workload(int size, bool local) {
    int width = 1;
    while (width * width * width < size) {
        width++;
    }
    Workload result;
    for (int index = 0; index < size; index++) {
        double x = (index % width) * 3 + jitter(index, 0);
        double y = ((index / width) % width) * 3 + jitter(index, 1);
        double z = (index / (width * width)) * 3 + jitter(index, 2);
        result.bounds.push_back({{x, y, z}, {x + 1, y + 1.3, z + 1.1}});
    }
    for (int index = 0; index < queryCount; index++) {
        int target = static_cast<int>((index * 57667LL + 17) % size);
        if (local) {
            result.sweeps.push_back(makeLocalQuery(result.bounds[target], index));
        } else {
            result.sweeps.push_back(makeQuery(result.bounds[target], index));
        }
    }
    return result;
}

void checkEquivalent(pg::Hit accelerated, pg::Hit linear) {
    if (accelerated.id != linear.id || accelerated.time != linear.time) {
        throw std::runtime_error("BVH differs from linear oracle");
    }
}

void runInvariants() {
    pg::Bounds repeated{{1, -1, -1}, {2, 1, 1}};
    pg::SahBvh tree(std::vector<pg::Bounds>(100, repeated));
    auto workspace = tree.workspace();
    pg::Sweep grazes{{0, 1, 1}, pg::axisX, {}, 1};
    checkEquivalent(tree.nearest(grazes, workspace), tree.nearestLinear(grazes));
    if (tree.nearest(grazes, workspace).id != 0) {
        throw std::runtime_error("wrong tie resolution");
    }
    pg::Sweep reverse{{3, 1, 1}, pg::axisX * -1, {}, 1};
    if (tree.nearest(reverse, workspace).time != 1) {
        throw std::runtime_error("closed negative-direction slab");
    }
    pg::SahBvh empty({});
    auto emptySpace = empty.workspace();
    if (empty.nearest(grazes, emptySpace).id >= 0) {
        throw std::runtime_error("empty scene");
    }
}

struct Timings {
    std::vector<double> tree;
    std::vector<double> linear;
    std::int64_t nodeTests = 0;
    std::int64_t leafTests = 0;
    int hits = 0;
};

double micros(Clock::duration elapsed) {
    return std::chrono::duration<double, std::micro>(elapsed).count();
}

#ifdef _WIN32
double calibrateCycleNanos() {
    ULONG64 startCycles = 0;
    ULONG64 endCycles = 0;
    auto startWall = Clock::now();
    QueryThreadCycleTime(GetCurrentThread(), &startCycles);
    volatile std::uint64_t sink = 0;
    while (std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - startWall).count() < 25) {
        sink += 1;
    }
    QueryThreadCycleTime(GetCurrentThread(), &endCycles);
    auto wallNanos = std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - startWall).count();
    if (endCycles <= startCycles) {
        return 1.0;
    }
    return static_cast<double>(wallNanos) / static_cast<double>(endCycles - startCycles);
}

std::int64_t now(bool cpuClock) {
    if (cpuClock) {
        static const double nanosPerCycle = calibrateCycleNanos();
        ULONG64 cycles = 0;
        if (!QueryThreadCycleTime(GetCurrentThread(), &cycles)) {
            throw std::runtime_error("current-thread CPU cycle clock is unavailable");
        }
        return static_cast<std::int64_t>(static_cast<double>(cycles) * nanosPerCycle);
    }
    return std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now().time_since_epoch()).count();
}
#else
std::int64_t now(bool cpuClock) {
    if (cpuClock) {
        timespec stamp{};
        if (clock_gettime(CLOCK_THREAD_CPUTIME_ID, &stamp) != 0) {
            throw std::runtime_error("current-thread CPU clock is unavailable");
        }
        return stamp.tv_sec * 1'000'000'000LL + stamp.tv_nsec;
    }
    return std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now().time_since_epoch()).count();
}
#endif

Timings measure(const pg::SahBvh& tree, pg::SahBvh::Workspace& workspace,
                const std::vector<pg::Sweep>& sweeps, bool cpuClock) {
    Timings times;
    for (int round = 0; round < rounds; round++) {
        for (int index = 0; index < queryCount; index++) {
            const pg::Sweep& sweep = sweeps[(index + 53 * round) % queryCount];
            auto start = now(cpuClock);
            pg::Hit accelerated = tree.nearest(sweep, workspace);
            auto middle = now(cpuClock);
            pg::Hit linear = tree.nearestLinear(sweep);
            auto end = now(cpuClock);
            times.tree.push_back((middle - start) / 1000.0);
            times.linear.push_back((end - middle) / 1000.0);
            checkEquivalent(accelerated, linear);
            times.nodeTests += accelerated.nodeTests;
            times.leafTests += accelerated.primitiveTests;
            if (accelerated.id >= 0) {
                times.hits++;
            }
        }
    }
    return times;
}

void runSize(int size, bool local, bool cpuClock) {
    Workload data = workload(size, local);
    auto start = Clock::now();
    pg::SahBvh tree(data.bounds);
    double buildMs = micros(Clock::now() - start) / 1000;
    auto workspace = tree.workspace();
    for (int round = 0; round < 3; round++) {
        for (const pg::Sweep& sweep : data.sweeps) {
            checkEquivalent(tree.nearest(sweep, workspace), tree.nearestLinear(sweep));
        }
    }
    Timings times = measure(tree, workspace, data.sweeps, cpuClock);
    std::sort(times.tree.begin(), times.tree.end());
    std::sort(times.linear.begin(), times.linear.end());
    double count = static_cast<double>(times.tree.size());
    auto p99 = static_cast<std::size_t>(std::ceil(count * .99) - 1);
    double treeMicros = times.tree[p99];
    double linearMicros = times.linear[p99];
    double speedup = 0.0;
    if (treeMicros > 0) {
        speedup = linearMicros / treeMicros;
    }
    std::cout << size << ',' << times.tree.size() << ',' << times.hits << ',' << buildMs << ','
              << times.nodeTests / count << ',' << times.leafTests / count << ','
              << treeMicros << ',' << linearMicros << ',' << speedup << '\n';
}
}

int main(int argc, const char* argv[]) {
    bool local = argc > 1 && std::string_view(argv[1]) == "local";
    bool cpuClock = argc > 2 && std::string_view(argv[2]) == "cpu";
    std::cout << std::fixed << std::setprecision(6);
    runInvariants();
    for (int size : {100, 1000, 10000, 50000}) {
        runSize(size, local, cpuClock);
    }
}
