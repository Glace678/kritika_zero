#include "shallow_water.hpp"

#include <bit>
#include <cstdint>
#include <iostream>
#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#endif

namespace {

using phase10::fluid::ShallowWater;
constexpr int WIDTH = 19;
constexpr int HEIGHT = 13;
constexpr int FIXTURES = 12;
constexpr int STEPS = 480;

void writeDouble(std::ostream& out, double value) {
    std::uint64_t bits = std::bit_cast<std::uint64_t>(value);
    for (int shift = 56; shift >= 0; shift -= 8) {
        out.put(static_cast<char>((bits >> shift) & 0xFFU));
    }
}

ShallowWater create(int caseIndex) {
    std::vector<double> bed(WIDTH * HEIGHT);
    std::vector<bool> mask(bed.size());
    for (int index = 0; index < WIDTH * HEIGHT; index++) {
        int mixed = (index * 7919 + caseIndex * 5693 + index * index) % 513;
        bed[index] = (mixed - 256) * 0x1.0p-9;
        mask[index] = caseIndex % 2 == 0 || (index + caseIndex) % 11 != 0;
    }
    ShallowWater water(WIDTH, HEIGHT, 0x1.0p-2, 0x1.8p-2, bed, mask, caseIndex % 3 != 1);
    water.initializeLake(0x1.0p-3);
    for (int y = 0; y < HEIGHT; y++) {
        for (int x = 0; x < WIDTH; x++) {
            ShallowWater::Cell cell = water.cell(x, y);
            if (cell.depth > 0x1.0p-5 && (x + y + caseIndex) % 3 == 0) {
                water.setCell(x, y, cell.depth, (y - 6) * 0x1.0p-11, (9 - x) * 0x1.0p-12);
            }
        }
    }
    return water;
}

void snapshot(const ShallowWater& water, std::ostream& out, double dt) {
    writeDouble(out, dt);
    writeDouble(out, water.volume());
    writeDouble(out, water.energy(0x1.0p-2));
    for (int y = 0; y < HEIGHT; y++) {
        for (int x = 0; x < WIDTH; x++) {
            ShallowWater::Cell cell = water.cell(x, y);
            writeDouble(out, cell.depth);
            writeDouble(out, cell.qx);
            writeDouble(out, cell.qy);
            if (water.active(x, y)) {
                ShallowWater::Gradient gradient = water.gradient(x, y);
                writeDouble(out, gradient.x);
                writeDouble(out, gradient.y);
            }
        }
    }
}

void caseRun(int caseIndex, std::ostream& out) {
    ShallowWater water = create(caseIndex);
    snapshot(water, out, 0.0);
    for (int step = 1; step <= STEPS; step++) {
        if (step % 37 == 0) {
            int x = 2 + step % 15;
            int y = 1 + (step / 3) % 10;
            water.impulse(x, y, 0x1.4p-7, -0x1.8p-8);
        }
        double dt = water.step(0x1.0p-6);
        if (step % 20 == 0) {
            snapshot(water, out, dt);
        }
    }
}

} // namespace

int main() {
#ifdef _WIN32
    _setmode(_fileno(stdout), _O_BINARY);
#endif
    for (int caseIndex = 0; caseIndex < FIXTURES; caseIndex++) {
        caseRun(caseIndex, std::cout);
    }
    return std::cout.good() ? 0 : 1;
}
