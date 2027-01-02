#include "geometry.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <optional>
#include <stdexcept>
#include <vector>

namespace phase10::geometry {
namespace {

using Expansion = std::vector<double>;
constexpr double expansionSafeFloor = 0x1p-250;

int signOf(double value) {
    if (value > 0) {
        return 1;
    }
    if (value < 0) {
        return -1;
    }
    return 0;
}

double maxComponentAbs(Vec vector) {
    return std::max(std::abs(vector.x), std::max(std::abs(vector.y), std::abs(vector.z)));
}

Vec scaleVector(Vec vector, int shift) {
    return {std::ldexp(vector.x, shift), std::ldexp(vector.y, shift), std::ldexp(vector.z, shift)};
}

bool isUnderflowed(double original, double scaled) {
    return original != 0.0 && std::abs(scaled) < expansionSafeFloor;
}

bool hasScaleUnderflow(Vec original, Vec scaled) {
    return isUnderflowed(original.x, scaled.x)
            || isUnderflowed(original.y, scaled.y)
            || isUnderflowed(original.z, scaled.z);
}

struct BigInt {
    bool neg = false;
    std::vector<std::uint32_t> limbs;

    void trim() {
        while (!limbs.empty() && limbs.back() == 0) {
            limbs.pop_back();
        }
        if (limbs.empty()) {
            neg = false;
        }
    }

    int sign() const {
        if (limbs.empty()) {
            return 0;
        }
        return neg ? -1 : 1;
    }
};

BigInt fromScaledDouble(double value, int minBitExp) {
    if (value == 0.0) {
        return {};
    }
    int exp = 0;
    double frac = std::frexp(std::abs(value), &exp);
    std::uint64_t mant = static_cast<std::uint64_t>(std::ldexp(frac, 53));
    int shiftBits = (exp - 53) - minBitExp;
    std::size_t wordShift = static_cast<std::size_t>(shiftBits / 32);
    unsigned rem = static_cast<unsigned>(shiftBits % 32);
    BigInt result;
    result.neg = value < 0.0;
    result.limbs.assign(wordShift + 3, 0);
    std::uint64_t low = mant << rem;
    result.limbs[wordShift] = static_cast<std::uint32_t>(low & 0xFFFFFFFFu);
    result.limbs[wordShift + 1] = static_cast<std::uint32_t>(low >> 32);
    if (rem > 0) {
        result.limbs[wordShift + 2] = static_cast<std::uint32_t>(mant >> (64 - rem));
    }
    result.trim();
    return result;
}

int compareMag(const BigInt& left, const BigInt& right) {
    if (left.limbs.size() != right.limbs.size()) {
        return left.limbs.size() < right.limbs.size() ? -1 : 1;
    }
    for (std::size_t idx = left.limbs.size(); idx-- > 0;) {
        if (left.limbs[idx] != right.limbs[idx]) {
            return left.limbs[idx] < right.limbs[idx] ? -1 : 1;
        }
    }
    return 0;
}

std::vector<std::uint32_t> addMag(const std::vector<std::uint32_t>& a, const std::vector<std::uint32_t>& b) {
    std::size_t len = std::max(a.size(), b.size());
    std::vector<std::uint32_t> out(len, 0);
    std::uint64_t carry = 0;
    for (std::size_t idx = 0; idx < len; idx++) {
        std::uint64_t sum = carry + (idx < a.size() ? a[idx] : 0u) + (idx < b.size() ? b[idx] : 0u);
        out[idx] = static_cast<std::uint32_t>(sum & 0xFFFFFFFFu);
        carry = sum >> 32;
    }
    if (carry != 0) {
        out.push_back(static_cast<std::uint32_t>(carry));
    }
    return out;
}

std::vector<std::uint32_t> subMag(const std::vector<std::uint32_t>& a, const std::vector<std::uint32_t>& b) {
    std::vector<std::uint32_t> out(a.size(), 0);
    std::int64_t borrow = 0;
    for (std::size_t idx = 0; idx < a.size(); idx++) {
        std::int64_t diff = static_cast<std::int64_t>(a[idx]) - (idx < b.size() ? b[idx] : 0u) - borrow;
        if (diff < 0) {
            diff += (1LL << 32);
            borrow = 1;
        } else {
            borrow = 0;
        }
        out[idx] = static_cast<std::uint32_t>(diff);
    }
    return out;
}

BigInt addBig(const BigInt& left, const BigInt& right) {
    BigInt result;
    if (left.neg == right.neg) {
        result.neg = left.neg;
        result.limbs = addMag(left.limbs, right.limbs);
    } else {
        int cmp = compareMag(left, right);
        if (cmp == 0) {
            return {};
        }
        result.neg = cmp > 0 ? left.neg : right.neg;
        result.limbs = cmp > 0 ? subMag(left.limbs, right.limbs) : subMag(right.limbs, left.limbs);
    }
    result.trim();
    return result;
}

BigInt subBig(const BigInt& left, BigInt right) {
    if (!right.limbs.empty()) {
        right.neg = !right.neg;
    }
    return addBig(left, right);
}

BigInt mulBig(const BigInt& left, const BigInt& right) {
    if (left.limbs.empty() || right.limbs.empty()) {
        return {};
    }
    BigInt result;
    result.neg = left.neg != right.neg;
    result.limbs.assign(left.limbs.size() + right.limbs.size(), 0);
    for (std::size_t i = 0; i < left.limbs.size(); i++) {
        std::uint64_t carry = 0;
        for (std::size_t j = 0; j < right.limbs.size(); j++) {
            std::uint64_t cur = result.limbs[i + j]
                    + static_cast<std::uint64_t>(left.limbs[i]) * right.limbs[j] + carry;
            result.limbs[i + j] = static_cast<std::uint32_t>(cur & 0xFFFFFFFFu);
            carry = cur >> 32;
        }
        result.limbs[i + right.limbs.size()] = static_cast<std::uint32_t>(carry);
    }
    result.trim();
    return result;
}

int exactSignBigInt(Vec anchor, Vec second, Vec third, Vec probe) {
    const std::array<double, 12> coords = {
        anchor.x, anchor.y, anchor.z, second.x, second.y, second.z,
        third.x, third.y, third.z, probe.x, probe.y, probe.z
    };
    int minBitExp = std::numeric_limits<int>::max();
    for (double value : coords) {
        if (value != 0.0) {
            int exp = 0;
            std::frexp(std::abs(value), &exp);
            minBitExp = std::min(minBitExp, exp - 53);
        }
    }
    if (minBitExp == std::numeric_limits<int>::max()) {
        return 0;
    }
    std::array<BigInt, 3> a = {
        fromScaledDouble(anchor.x, minBitExp),
        fromScaledDouble(anchor.y, minBitExp),
        fromScaledDouble(anchor.z, minBitExp)
    };
    auto edge = [&](Vec point) {
        return std::array<BigInt, 3>{
            subBig(fromScaledDouble(point.x, minBitExp), a[0]),
            subBig(fromScaledDouble(point.y, minBitExp), a[1]),
            subBig(fromScaledDouble(point.z, minBitExp), a[2])
        };
    };
    auto b1 = edge(second);
    auto b2 = edge(third);
    auto b3 = edge(probe);
    BigInt c0 = subBig(mulBig(b2[1], b3[2]), mulBig(b2[2], b3[1]));
    BigInt c1 = subBig(mulBig(b2[2], b3[0]), mulBig(b2[0], b3[2]));
    BigInt c2 = subBig(mulBig(b2[0], b3[1]), mulBig(b2[1], b3[0]));
    BigInt det = addBig(addBig(mulBig(b1[0], c0), mulBig(b1[1], c1)), mulBig(b1[2], c2));
    return det.sign();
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

Expansion multiply(const Expansion& left, const Expansion& right, bool& nonFinite) {
    Expansion result;
    for (double leftTerm : left) {
        for (double rightTerm : right) {
            double high = leftTerm * rightTerm;
            double low = std::fma(leftTerm, rightTerm, -high);
            if (!std::isfinite(high) || !std::isfinite(low)) {
                nonFinite = true;
                return {};
            }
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

std::optional<int> exactSign(Vec anchor, Vec second, Vec third, Vec probe) {
    auto firstEdge = exactVectorDifference(second, anchor);
    auto secondEdge = exactVectorDifference(third, anchor);
    auto thirdEdge = exactVectorDifference(probe, anchor);
    Expansion determinant;
    bool nonFinite = false;
    for (int axis = 0; axis < 3; axis++) {
        int next = (axis + 1) % 3;
        int last = (axis + 2) % 3;
        Expansion plus = multiply(secondEdge[next], thirdEdge[last], nonFinite);
        Expansion minus = multiply(secondEdge[last], thirdEdge[next], nonFinite);
        addScaled(determinant, multiply(firstEdge[axis], plus, nonFinite), 1);
        addScaled(determinant, multiply(firstEdge[axis], minus, nonFinite), -1);
        if (nonFinite) {
            return {};
        }
    }
    if (determinant.empty()) {
        return 0;
    }
    if (!std::isfinite(determinant.back())) {
        return {};
    }
    return signOf(determinant.back());
}

int scaledSign(Vec anchor, Vec second, Vec third, Vec probe,
               Vec origAnchor, Vec origSecond, Vec origThird, Vec origProbe) {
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
    if (std::isfinite(determinant) && std::isfinite(scale)
            && std::abs(determinant) > relativeGuard * scale
            && scale >= std::numeric_limits<double>::min()) {
        return signOf(determinant);
    }
    std::optional<int> exact = exactSign(anchor, second, third, probe);
    if (exact) {
        return *exact;
    }
    return exactSignBigInt(origAnchor, origSecond, origThird, origProbe);
}

}

// Sign, not magnitude. Vertices are uniformly power-of-two scaled into [-1, 1]
// without rounding error; extreme mixed-scale underflow uses exact BigInt arithmetic.
int orient3(Vec anchor, Vec second, Vec third, Vec probe) {
    if (!isFinite(anchor) || !isFinite(second) || !isFinite(third) || !isFinite(probe)) {
        throw std::invalid_argument("non-finite orient3 input");
    }
    double maxAbs = std::max(
            std::max(maxComponentAbs(anchor), maxComponentAbs(second)),
            std::max(maxComponentAbs(third), maxComponentAbs(probe)));
    if (maxAbs == 0.0) {
        return 0;
    }
    int exp = 0;
    std::frexp(maxAbs, &exp);
    int shift = -exp;
    Vec scaledAnchor = scaleVector(anchor, shift);
    Vec scaledSecond = scaleVector(second, shift);
    Vec scaledThird = scaleVector(third, shift);
    Vec scaledProbe = scaleVector(probe, shift);
    if (hasScaleUnderflow(anchor, scaledAnchor)
            || hasScaleUnderflow(second, scaledSecond)
            || hasScaleUnderflow(third, scaledThird)
            || hasScaleUnderflow(probe, scaledProbe)) {
        return exactSignBigInt(anchor, second, third, probe);
    }
    return scaledSign(scaledAnchor, scaledSecond, scaledThird, scaledProbe,
                      anchor, second, third, probe);
}

}
