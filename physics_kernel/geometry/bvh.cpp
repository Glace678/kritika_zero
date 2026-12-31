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

bool isFiniteVec(const Vec& vec) {
    return std::isfinite(vec.x) && std::isfinite(vec.y) && std::isfinite(vec.z);
}

void validateBounds(const Bounds& bounds) {
    if (!isFiniteVec(bounds.min) || !isFiniteVec(bounds.max)) {
        throw std::invalid_argument("non-finite bounds");
    }
    if (bounds.min.x > bounds.max.x || bounds.min.y > bounds.max.y || bounds.min.z > bounds.max.z) {
        throw std::invalid_argument("inverted bounds");
    }
}

void validateSweep(const Sweep& sweep) {
    if (!isFiniteVec(sweep.origin) || !isFiniteVec(sweep.velocity)
            || !isFiniteVec(sweep.halfExtent) || !std::isfinite(sweep.duration)) {
        throw std::invalid_argument("non-finite sweep");
    }
    if (sweep.duration < 0 || sweep.halfExtent.x < 0 || sweep.halfExtent.y < 0 || sweep.halfExtent.z < 0) {
        throw std::invalid_argument("negative sweep parameter");
    }
}

int binIndex(double centroid, double min, double span) {
    const double scaled = ((centroid - min) / span) * binsPerAxis;
    if (!std::isfinite(scaled) || scaled <= 0.0) {
        return 0;
    }
    if (scaled >= static_cast<double>(binsPerAxis - 1)) {
        return binsPerAxis - 1;
    }
    return std::clamp(static_cast<int>(scaled), 0, binsPerAxis - 1);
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
                         double origin, double speed, double& entry, double& exit) {
    const double low = minimum - halfExtent;
    const double high = maximum + halfExtent;
    if (speed == 0) {
        return !(origin < low || origin > high);
    }
    const double first = (low - origin) / speed;
    const double second = (high - origin) / speed;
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
    return 2 * ((x * y + y * z) + z * x);
}

double Bounds::centroid(int axis) const {
    return min.axis(axis) * 0.5 + max.axis(axis) * 0.5;
}

double Bounds::entryTime(const Sweep& sweep, double limit) const {
    double entry = 0;
    double exit = limit;
    for (int axis = 0; axis < 3; axis++) {
        double low = min.axis(axis) - sweep.halfExtent.axis(axis);
        double high = max.axis(axis) + sweep.halfExtent.axis(axis);
        double origin = sweep.origin.axis(axis);
        double speed = sweep.velocity.axis(axis);
        if (speed == 0) {
            if (origin < low || origin > high) {
                return infinity;
            }
            continue;
        }
        double first = (low - origin) / speed;
        double second = (high - origin) / speed;
        entry = std::max(entry, std::min(first, second));
        exit = std::min(exit, std::max(first, second));
        if (entry > exit) {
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
    if (count <= targetLeafSize || node.bounds.area() == 0) {
        return;
    }
    Split best;
    for (int axis = 0; axis < 3; axis++) {
        Split candidate = bestSplit(node, axis);
        if (candidate.cost < best.cost) {
            best = candidate;
        }
    }
    if (best.axis < 0 || best.cost >= count * node.bounds.area()) {
        return;
    }
    int middle = partition(node, best);
    if (middle == node.start || middle == node.end) {
        throw std::logic_error("SAH partition does not match bin counts");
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
    if (!(span > 0)) {
        return best;
    }
    std::array<Bin, binsPerAxis> bins{};
    for (int index = node.start; index < node.end; index++) {
        const Bounds& bounds = primitives_[index].bounds;
        bins[binIndex(bounds.centroid(axis), min, span)].append(bounds, 1);
    }
    std::array<Bin, binsPerAxis> suffix{};
    Bin right;
    for (int bin = binsPerAxis - 1; bin >= 0; bin--) {
        suffix[bin] = right;
        right.append(bins[bin].bounds, bins[bin].count);
    }
    Bin left;
    double parentArea = node.bounds.area();
    for (int bin = 0; bin < binsPerAxis - 1; bin++) {
        left.append(bins[bin].bounds, bins[bin].count);
        right = suffix[bin];
        if (left.count != 0 && right.count != 0) {
            double cost = left.count * left.bounds.area() + right.count * right.bounds.area();
            if (parentArea + cost < best.cost) {
                best = {axis, bin, min, span, parentArea + cost};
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
