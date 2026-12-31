#include "geometry.hpp"

#include <cmath>
#include <stdexcept>
#include <vector>

namespace phase10::geometry {
namespace {

using Expansion = std::vector<double>;

int signOf(double value) {
    if (value > 0) {
        return 1;
    }
    if (value < 0) {
        return -1;
    }
    return 0;
}

Expansion grow(const Expansion& expansion, double tail) {
    if (tail == 0) {
        return expansion;
    }
    Expansion result;
    result.reserve(expansion.size() + 1);
    for (double word : expansion) {
        double high = tail + word;
        double wordRounded = high - tail;
        double low = (tail - (high - wordRounded)) + (word - wordRounded);
        if (low != 0) {
            result.push_back(low);
        }
        tail = high;
    }
    if (tail != 0) {
        result.push_back(tail);
    }
    return result;
}

std::array<Expansion, 3> exactVectorDifference(Vec left, Vec right) {
    std::array<Expansion, 3> result;
    for (int axis = 0; axis < 3; axis++) {
        result[axis] = grow({-right.axis(axis)}, left.axis(axis));
    }
    return result;
}

Expansion multiply(const Expansion& left, const Expansion& right) {
    Expansion result;
    for (double leftTerm : left) {
        for (double rightTerm : right) {
            double high = leftTerm * rightTerm;
            double low = std::fma(leftTerm, rightTerm, -high);
            result = grow(result, low);
            result = grow(result, high);
        }
    }
    return result;
}

void addScaled(Expansion& accumulator, const Expansion& operand, int sign) {
    for (double term : operand) {
        accumulator = grow(accumulator, sign * term);
    }
}

int exactSign(Vec anchor, Vec second, Vec third, Vec probe) {
    auto firstEdge = exactVectorDifference(second, anchor);
    auto secondEdge = exactVectorDifference(third, anchor);
    auto thirdEdge = exactVectorDifference(probe, anchor);
    Expansion determinant;
    for (int axis = 0; axis < 3; axis++) {
        int next = (axis + 1) % 3;
        int last = (axis + 2) % 3;
        Expansion plus = multiply(secondEdge[next], thirdEdge[last]);
        Expansion minus = multiply(secondEdge[last], thirdEdge[next]);
        addScaled(determinant, multiply(firstEdge[axis], plus), 1);
        addScaled(determinant, multiply(firstEdge[axis], minus), -1);
    }
    if (determinant.empty()) {
        return 0;
    }
    return signOf(determinant.back());
}

}

// Sign, not magnitude. The determinant filter defers ambiguous values to
// exact expansions of the original represented coordinates, not rounded edges.
int orient3(Vec anchor, Vec second, Vec third, Vec probe) {
    if (!isFinite(anchor) || !isFinite(second) || !isFinite(third) || !isFinite(probe)) {
        throw std::invalid_argument("non-finite orient3 input");
    }
    constexpr double relativeGuard = 0x1p-48;
    Vec firstEdge = second - anchor;
    Vec secondEdge = third - anchor;
    Vec thirdEdge = probe - anchor;
    double determinant = firstEdge.cross(secondEdge).dot(thirdEdge);
    double secondTimesThirdX = std::abs(secondEdge.y * thirdEdge.z) + std::abs(secondEdge.z * thirdEdge.y);
    double secondTimesThirdY = std::abs(secondEdge.z * thirdEdge.x) + std::abs(secondEdge.x * thirdEdge.z);
    double secondTimesThirdZ = std::abs(secondEdge.x * thirdEdge.y) + std::abs(secondEdge.y * thirdEdge.x);
    double scale = std::abs(firstEdge.x) * secondTimesThirdX
            + std::abs(firstEdge.y) * secondTimesThirdY
            + std::abs(firstEdge.z) * secondTimesThirdZ;
    if (std::abs(determinant) > relativeGuard * scale && scale >= std::numeric_limits<double>::min()) {
        return signOf(determinant);
    }
    return exactSign(anchor, second, third, probe);
}

}
