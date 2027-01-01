#include "geometry.hpp"

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <limits>
#include <stdexcept>
#include <utility>

namespace phase10::geometry {

// Static bounds in metres, closed ray/sweep intervals in seconds. The SAH build
// and nearest-first traversal are iterative; degenerate centroid bins become leaves.
namespace {
constexpr int binsPerAxis = 16;
constexpr int targetLeafSize = 4;

void validateBounds(const Bounds& bounds) {
    if (!isFinite(bounds.min) || !isFinite(bounds.max)) {
        throw std::invalid_argument("non-finite bounds");
    }
    if (bounds.min.x > bounds.max.x || bounds.min.y > bounds.max.y || bounds.min.z > bounds.max.z) {
        throw std::invalid_argument("inverted bounds");
    }
}

void validateSweep(const Sweep& sweep) {
    if (!isFinite(sweep.origin) || !isFinite(sweep.velocity)
            || !isFinite(sweep.halfExtent) || !std::isfinite(sweep.duration)) {
        throw std::invalid_argument("non-finite sweep");
    }
    if (sweep.duration < 0 || sweep.halfExtent.x < 0 || sweep.halfExtent.y < 0 || sweep.halfExtent.z < 0) {
        throw std::invalid_argument("negative sweep parameter");
    }
}

int binIndex(double centroid, double min, double span) {
    const bool halfScaled = span < 0.0;
    const double effectiveSpan = halfScaled ? -span : span;
    const double offset = halfScaled ? (centroid * 0.5 - min) : (centroid - min);
    const double scaled = (offset / effectiveSpan) * binsPerAxis;
    if (!std::isfinite(scaled) || scaled <= 0.0) {
        return 0;
    }
    if (scaled >= static_cast<double>(binsPerAxis - 1)) {
        return binsPerAxis - 1;
    }
    return std::clamp(static_cast<int>(scaled), 0, binsPerAxis - 1);
}

double overflowSafeArea(const Bounds& bounds) {
    const double hx = bounds.max.x * 0.5 - bounds.min.x * 0.5;
    const double hy = bounds.max.y * 0.5 - bounds.min.y * 0.5;
    const double hz = bounds.max.z * 0.5 - bounds.min.z * 0.5;
    int positiveAxes = 0;
    if (hx > 0.0) {
        positiveAxes++;
    }
    if (hy > 0.0) {
        positiveAxes++;
    }
    if (hz > 0.0) {
        positiveAxes++;
    }
    if (positiveAxes < 2) {
        return 0.0;
    }
    const double quarterArea = 2.0 * ((hx * hy + hy * hz) + hz * hx);
    if (std::isfinite(quarterArea)) {
        return quarterArea * 4.0;
    }
    return infinity;
}

double maxHalfExtent(const Bounds& bounds) {
    const double hx = bounds.max.x * 0.5 - bounds.min.x * 0.5;
    const double hy = bounds.max.y * 0.5 - bounds.min.y * 0.5;
    const double hz = bounds.max.z * 0.5 - bounds.min.z * 0.5;
    return std::max(hx, std::max(hy, hz));
}

double normalizedArea(const Bounds& bounds, double halfScale) {
    const double nx = (bounds.max.x * 0.5 - bounds.min.x * 0.5) / halfScale;
    const double ny = (bounds.max.y * 0.5 - bounds.min.y * 0.5) / halfScale;
    const double nz = (bounds.max.z * 0.5 - bounds.min.z * 0.5) / halfScale;
    return 2.0 * ((nx * ny + ny * nz) + nz * nx);
}

double areaScaleFor(const Bounds& bounds, double parentArea, int count) {
    if (std::isfinite(parentArea) && std::isfinite(count * parentArea)) {
        return 0.0;
    }
    return maxHalfExtent(bounds);
}

double effectiveArea(const Bounds& bounds, double areaScale) {
    return areaScale > 0.0 ? normalizedArea(bounds, areaScale) : bounds.area();
}

double safeDivide(double numerator, double denominator, double rawDenominator) {
    if (denominator != 0.0) {
        return numerator / denominator;
    }
    if (numerator == 0.0) {
        return 0.0;
    }
    return (numerator > 0.0) == (rawDenominator > 0.0) ? infinity : -infinity;
}

template <typename Primitive>
double centroidHalfSpan(const std::vector<Primitive>& primitives, int start, int end, int axis) {
    double minCenter = infinity;
    double maxCenter = -infinity;
    for (int i = start; i < end; i++) {
        double center = primitives[i].bounds.centroid(axis);
        minCenter = std::min(minCenter, center);
        maxCenter = std::max(maxCenter, center);
    }
    double halfSpan = maxCenter * 0.5 - minCenter * 0.5;
    if (halfSpan > 0.0) {
        return halfSpan;
    }
    return maxCenter > minCenter ? std::numeric_limits<double>::min() : 0.0;
}

template <typename Primitive>
int medianPartition(std::vector<Primitive>& primitives, int start, int end) {
    int bestAxis = -1;
    double bestHalfSpan = 0.0;
    for (int axis = 0; axis < 3; axis++) {
        double halfSpan = centroidHalfSpan(primitives, start, end, axis);
        if (halfSpan > bestHalfSpan) {
            bestHalfSpan = halfSpan;
            bestAxis = axis;
        }
    }
    if (bestAxis < 0) {
        return -1;
    }
    std::sort(primitives.begin() + start, primitives.begin() + end,
              [bestAxis](const Primitive& a, const Primitive& b) {
                  double ca = a.bounds.centroid(bestAxis);
                  double cb = b.bounds.centroid(bestAxis);
                  return ca != cb ? ca < cb : a.id < b.id;
              });
    return start + ((end - start) / 2);
}

struct Bin {
    int count = 0;
    Bounds bounds{};

    void append(const Bounds& moreBounds, int moreCount) {
        if (moreCount == 0) {
            return;
        }
        if (count == 0) {
            bounds = moreBounds;
        } else {
            bounds = bounds.merge(moreBounds);
        }
        count += moreCount;
    }
};
// Match Bounds::entryTime's closed interval operations exactly, but read XYZ fields directly.
// Use this only for tree nodes: the primitive oracle and scan retain their existing path.
inline bool clipNodeAxis(double minimum, double maximum, double halfExtent,
                         double origin, double rawSpeed, double& entry, double& exit) {
    double lowDiff = (minimum - halfExtent) - origin;
    double highDiff = (maximum + halfExtent) - origin;
    double speed = rawSpeed;
    if (!std::isfinite(lowDiff) || !std::isfinite(highDiff)) {
        lowDiff = minimum * 0.25 - halfExtent * 0.25 - origin * 0.25;
        highDiff = maximum * 0.25 + halfExtent * 0.25 - origin * 0.25;
        speed = rawSpeed * 0.25;
    }
    if (rawSpeed == 0.0) {
        return !(lowDiff > 0.0 || highDiff < 0.0);
    }
    const double first = safeDivide(lowDiff, speed, rawSpeed);
    const double second = safeDivide(highDiff, speed, rawSpeed);
    entry = std::max(entry, std::min(first, second));
    exit = std::min(exit, std::max(first, second));
    return !(entry > exit);
}

double nodeEntryTime(const Bounds& bounds, const Sweep& sweep, double limit) {
    double entry = 0;
    double exit = limit;
    if (!clipNodeAxis(bounds.min.x, bounds.max.x, sweep.halfExtent.x,
                      sweep.origin.x, sweep.velocity.x, entry, exit) ||
        !clipNodeAxis(bounds.min.y, bounds.max.y, sweep.halfExtent.y,
                      sweep.origin.y, sweep.velocity.y, entry, exit) ||
        !clipNodeAxis(bounds.min.z, bounds.max.z, sweep.halfExtent.z,
                      sweep.origin.z, sweep.velocity.z, entry, exit)) {
        return infinity;
    }
    return entry;
}

}

Bounds Bounds::merge(const Bounds& other) const {
    return {{std::min(min.x, other.min.x), std::min(min.y, other.min.y), std::min(min.z, other.min.z)},
            {std::max(max.x, other.max.x), std::max(max.y, other.max.y), std::max(max.z, other.max.z)}};
}

double Bounds::area() const {
    double x = max.x - min.x;
    double y = max.y - min.y;
    double z = max.z - min.z;
    double result = 2.0 * ((x * y + y * z) + z * x);
    if (std::isfinite(result)) {
        return result;
    }
    return overflowSafeArea(*this);
}

double Bounds::centroid(int axis) const {
    return min.axis(axis) * 0.5 + max.axis(axis) * 0.5;
}

double Bounds::entryTime(const Sweep& sweep, double limit) const {
    double entry = 0;
    double exit = limit;
    for (int axis = 0; axis < 3; axis++) {
        if (!clipNodeAxis(min.axis(axis), max.axis(axis), sweep.halfExtent.axis(axis),
                          sweep.origin.axis(axis), sweep.velocity.axis(axis), entry, exit)) {
            return infinity;
        }
    }
    return entry;
}

SahBvh::SahBvh(const std::vector<Bounds>& bounds) {
    if (bounds.size() > static_cast<std::size_t>(std::numeric_limits<int>::max())) {
        throw std::invalid_argument("bounds size exceeds int limit");
    }
    primitives_.reserve(bounds.size());
    for (const Bounds& item : bounds) {
        validateBounds(item);
        int id = static_cast<int>(primitives_.size());
        primitives_.push_back({id, item});
    }
    build();
}

void SahBvh::build() {
    if (primitives_.empty()) {
        return;
    }
    nodes_.push_back({0, static_cast<int>(primitives_.size()), {}});
    std::vector<int> pending{0};
    while (!pending.empty()) {
        int index = pending.back();
        pending.pop_back();
        Node& node = nodes_[index];
        node.bounds = computeBounds(node.start, node.end);
        splitNode(index, pending);
    }
}

void SahBvh::splitNode(int nodeIndex, std::vector<int>& pending) {
    Node node = nodes_[nodeIndex];
    int count = node.end - node.start;
    double parentArea = node.bounds.area();
    if (count <= targetLeafSize || parentArea == 0.0) {
        return;
    }
    double areaScale = areaScaleFor(node.bounds, parentArea, count);
    double effectiveParentArea = effectiveArea(node.bounds, areaScale);
    Split best;
    for (int axis = 0; axis < 3; axis++) {
        Split candidate = bestSplit(node, axis);
        if (candidate.cost < best.cost) {
            best = candidate;
        }
    }
    int middle = -1;
    bool scaleUnderflow = areaScale > 0.0 && effectiveParentArea == 0.0;
    if (best.axis < 0 || scaleUnderflow) {
        middle = medianPartition(primitives_, node.start, node.end);
        if (middle < 0) {
            return;
        }
    } else {
        if (best.cost >= count * effectiveParentArea) {
            return;
        }
        middle = partition(node, best);
        if (middle == node.start || middle == node.end) {
            throw std::logic_error("SAH partition does not match bin counts");
        }
    }
    int left = static_cast<int>(nodes_.size());
    int right = left + 1;
    nodes_[nodeIndex].left = left;
    nodes_[nodeIndex].right = right;
    nodes_.push_back({node.start, middle, {}});
    nodes_.push_back({middle, node.end, {}});
    pending.push_back(right);
    pending.push_back(left);
}

Bounds SahBvh::computeBounds(int start, int end) const {
    Bounds bounds = primitives_[start].bounds;
    for (int index = start + 1; index < end; index++) {
        bounds = bounds.merge(primitives_[index].bounds);
    }
    return bounds;
}

SahBvh::Split SahBvh::bestSplit(const Node& node, int axis) const {
    double min = infinity;
    double max = -infinity;
    for (int index = node.start; index < node.end; index++) {
        double center = primitives_[index].bounds.centroid(axis);
        min = std::min(min, center);
        max = std::max(max, center);
    }
    double span = max - min;
    Split best;
    if (!(span > 0.0)) {
        return best;
    }
    bool halfScaled = !std::isfinite(span);
    double binMin = halfScaled ? min * 0.5 : min;
    double binSpan = halfScaled ? (max * 0.5 - binMin) : span;
    if (!(binSpan > 0.0)) {
        return best;
    }
    double encodedSpan = halfScaled ? -binSpan : binSpan;
    std::array<Bin, binsPerAxis> bins{};
    for (int index = node.start; index < node.end; index++) {
        const Bounds& bounds = primitives_[index].bounds;
        bins[binIndex(bounds.centroid(axis), binMin, encodedSpan)].append(bounds, 1);
    }
    std::array<Bin, binsPerAxis> suffix{};
    Bin right;
    for (int bin = binsPerAxis - 1; bin >= 0; bin--) {
        suffix[bin] = right;
        right.append(bins[bin].bounds, bins[bin].count);
    }
    Bin left;
    int count = node.end - node.start;
    double areaScale = areaScaleFor(node.bounds, node.bounds.area(), count);
    double parentArea = effectiveArea(node.bounds, areaScale);
    for (int bin = 0; bin < binsPerAxis - 1; bin++) {
        left.append(bins[bin].bounds, bins[bin].count);
        right = suffix[bin];
        if (left.count != 0 && right.count != 0) {
            double cost = left.count * effectiveArea(left.bounds, areaScale)
                    + right.count * effectiveArea(right.bounds, areaScale);
            if (parentArea + cost < best.cost) {
                best = {axis, bin, binMin, encodedSpan, parentArea + cost};
            }
        }
    }
    return best;
}

int SahBvh::partition(const Node& node, const Split& split) {
    int left = node.start;
    int right = node.end - 1;
    while (left <= right) {
        double center = primitives_[left].bounds.centroid(split.axis);
        if (binIndex(center, split.min, split.span) <= split.bin) {
            left++;
        } else {
            std::swap(primitives_[left], primitives_[right]);
            right--;
        }
    }
    return left;
}

SahBvh::Workspace SahBvh::workspace() const {
    Workspace result;
    result.reserve(nodes_.size());
    return result;
}

Hit SahBvh::nearest(const Sweep& sweep, Workspace& workspace) const {
    validateSweep(sweep);
    Hit hit{-1, sweep.duration, 0, 0};
    workspace.clear();
    if (nodes_.empty()) {
        return hit;
    }
    auto push = [&workspace, &hit](int index, double entry) {
        hit.nodeTests++;
        if (entry <= hit.time) {
            workspace.push_back({index, entry});
        }
    };
    push(0, nodeEntryTime(nodes_.front().bounds, sweep, hit.time));
    while (!workspace.empty()) {
        Entry entry = workspace.back();
        workspace.pop_back();
        if (entry.time > hit.time) {
            continue;
        }
        const Node& node = nodes_[entry.node];
        if (node.left < 0) {
            scan(node.start, node.end, sweep, hit);
            continue;
        }
        double leftEntry = nodeEntryTime(nodes_[node.left].bounds, sweep, hit.time);
        double rightEntry = nodeEntryTime(nodes_[node.right].bounds, sweep, hit.time);
        if (leftEntry <= rightEntry) {
            push(node.right, rightEntry);
            push(node.left, leftEntry);
        } else {
            push(node.left, leftEntry);
            push(node.right, rightEntry);
        }
    }
    return hit;
}

Hit SahBvh::nearestLinear(const Sweep& sweep) const {
    validateSweep(sweep);
    Hit hit{-1, sweep.duration, 0, 0};
    scan(0, static_cast<int>(primitives_.size()), sweep, hit);
    return hit;
}

void SahBvh::scan(int start, int end, const Sweep& sweep, Hit& hit) const {
    for (int index = start; index < end; index++) {
        const Primitive& primitive = primitives_[index];
        double entry = primitive.bounds.entryTime(sweep, hit.time);
        hit.primitiveTests++;
        if (entry < hit.time || (entry == hit.time && (hit.id < 0 || primitive.id < hit.id))) {
            hit.id = primitive.id;
            hit.time = entry;
        }
    }
}

}
