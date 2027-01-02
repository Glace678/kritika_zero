#include "geometry.hpp"

#include <algorithm>
#include <cmath>
#include <map>
#include <optional>
#include <set>
#include <stdexcept>
#include <utility>

namespace phase10::geometry {
namespace {

// Face planes bound an inner polytope. Directed edges must have exactly one
// reverse partner; only vertices referenced by live faces count toward Euler.
struct Edge {
    int from;
    int to;

    Edge reverse() const {
        return {to, from};
    }

    auto operator<=>(const Edge&) const = default;
};

struct Face {
    int first;
    int second;
    int third;
    Vec normal;
    double distance;

    std::array<Edge, 3> edges() const {
        return {{{first, second}, {second, third}, {third, first}}};
    }
};

struct Topology {
    int vertices;
    int edges;
    int faces;
};

std::optional<Topology> verifyTopology(const std::vector<Face>& faces) {
    std::set<int> vertices;
    std::set<Edge> directed;
    for (const Face& face : faces) {
        for (Edge edge : face.edges()) {
            if (!directed.insert(edge).second) {
                return {};
            }
            vertices.insert(edge.from);
        }
    }
    for (Edge edge : directed) {
        if (!directed.contains(edge.reverse())) {
            return {};
        }
    }
    int vertexCount = static_cast<int>(vertices.size());
    int edgeCount = static_cast<int>(directed.size() / 2);
    int faceCount = static_cast<int>(faces.size());
    if (vertexCount - edgeCount + faceCount != 2) {
        return {};
    }
    return Topology{vertexCount, edgeCount, faceCount};
}

void addBoundary(std::vector<Edge>& horizon, const Face& face) {
    for (Edge edge : face.edges()) {
        auto reverse = std::find(horizon.begin(), horizon.end(), edge.reverse());
        if (reverse != horizon.end()) {
            horizon.erase(reverse);
        } else {
            horizon.push_back(edge);
        }
    }
}

bool isSingleLoop(const std::vector<Edge>& horizon) {
    if (horizon.size() < 3) {
        return false;
    }
    std::map<int, int> edges;
    std::set<int> ends;
    for (Edge edge : horizon) {
        if (!edges.emplace(edge.from, edge.to).second || !ends.insert(edge.to).second) {
            return false;
        }
    }
    int start = horizon.front().from;
    int cursor = start;
    for (std::size_t visited = 1; visited <= horizon.size(); visited++) {
        auto next = edges.find(cursor);
        if (next == edges.end()) {
            return false;
        }
        cursor = next->second;
        if (cursor == start) {
            return visited == horizon.size();
        }
    }
    return false;
}

bool contains(const std::vector<Vec>& vertices, Vec point) {
    return std::any_of(vertices.begin(), vertices.end(), [point](Vec vertex) {
        return vertex.x == point.x && vertex.y == point.y && vertex.z == point.z;
    });
}

std::optional<Vec> scaledUnit(Vec value) {
    double maxAbs = std::max(std::abs(value.x), std::max(std::abs(value.y), std::abs(value.z)));
    if (!(maxAbs > 0.0) || !std::isfinite(maxAbs)) {
        return {};
    }
    int exp = 0;
    std::frexp(maxAbs, &exp);
    int shift = 1 - exp;
    Vec scaled{std::ldexp(value.x, shift), std::ldexp(value.y, shift), std::ldexp(value.z, shift)};
    double len = scaled.norm();
    if (!(len > 0.0) || !std::isfinite(len)) {
        return {};
    }
    return scaled * (1.0 / len);
}

std::optional<Vec> scaledCrossUnit(Vec anchor, Vec second, Vec third) {
    std::optional<Vec> edge1 = scaledUnit(second - anchor);
    std::optional<Vec> edge2 = scaledUnit(third - anchor);
    if (!edge1 || !edge2) {
        return {};
    }
    return scaledUnit(edge1->cross(*edge2));
}

std::vector<Vec> seedDirections(const std::vector<Vec>& simplex) {
    std::vector<Vec> directions;
    if (simplex.size() >= 3) {
        if (std::optional<Vec> normal = scaledCrossUnit(simplex.front(), simplex[1], simplex[2])) {
            directions.push_back(*normal);
            directions.push_back(*normal * -1);
        }
    }
    for (int x = -1; x <= 1; x++) {
        for (int y = -1; y <= 1; y++) {
            for (int z = -1; z <= 1; z++) {
                if (x != 0 || y != 0 || z != 0) {
                    directions.push_back({double(x), double(y), double(z)});
                }
            }
        }
    }
    return directions;
}

std::vector<Vec> tetraWithNewTip(const std::vector<Vec>& vertices) {
    if (vertices.size() < 4) {
        return {};
    }
    std::size_t tip = vertices.size() - 1;
    Vec fourth = vertices[tip];
    for (std::size_t first = 0; first < tip; first++) {
        for (std::size_t second = first + 1; second < tip; second++) {
            for (std::size_t third = second + 1; third < tip; third++) {
                Vec anchor = vertices[first];
                Vec secondPoint = vertices[second];
                Vec thirdPoint = vertices[third];
                if (interiorMargin(anchor, secondPoint, thirdPoint, fourth) > 1e-14
                        && containsOriginStrictly(anchor, secondPoint, thirdPoint, fourth)) {
                    return {anchor, secondPoint, thirdPoint, fourth};
                }
            }
        }
    }
    return {};
}

Vec sampleSupport(const Support& support, Vec direction) {
    Vec point = support(direction);
    if (!isFinite(point)) {
        throw std::invalid_argument("non-finite support point");
    }
    return point;
}

std::vector<Vec> seed(const Support& support, const std::vector<Vec>& simplex) {
    std::vector<Vec> vertices(simplex);
    std::vector<Vec> found = tetraWithNewTip(vertices);
    if (!found.empty()) {
        return found;
    }
    for (Vec direction : seedDirections(simplex)) {
        Vec corner = sampleSupport(support, direction);
        if (contains(vertices, corner)) {
            continue;
        }
        vertices.push_back(corner);
        found = tetraWithNewTip(vertices);
        if (!found.empty()) {
            return found;
        }
    }
    return {};
}

class Hull {
public:
    static std::optional<Hull> create(std::vector<Vec> seed) {
        if (seed.size() < 4) {
            return {};
        }
        Hull hull(std::move(seed));
        std::array<std::optional<Face>, 4> initial = {
            hull.outwardFace(0, 1, 2),
            hull.outwardFace(0, 1, 3),
            hull.outwardFace(0, 2, 3),
            hull.outwardFace(1, 2, 3)
        };
        hull.faces_.reserve(4);
        for (const std::optional<Face>& candidate : initial) {
            if (!candidate || !std::isfinite(candidate->distance) || !(candidate->distance > 0)) {
                return {};
            }
            hull.faces_.push_back(*candidate);
        }
        std::optional<Topology> topology = verifyTopology(hull.faces_);
        if (!topology) {
            return {};
        }
        hull.topology_ = *topology;
        return hull;
    }

    EpaResult refine(const Support& support, double tolerance) {
        constexpr int maxExpansions = 256;
        for (int iteration = 0; iteration <= maxExpansions; iteration++) {
            auto lessDistance = [](const Face& first, const Face& second) {
                return first.distance < second.distance;
            };
            Face nearest = *std::min_element(faces_.begin(), faces_.end(), lessDistance);
            Vec point = sampleSupport(support, nearest.normal);
            double supportProjection = point.dot(nearest.normal);
            if (!std::isfinite(supportProjection)) {
                return result(EpaState::unresolved, nearest, infinity);
            }
            double upper = std::max(nearest.distance, supportProjection);
            double effectiveTolerance = std::max(tolerance, std::max(1.0, upper) * 0x1p-44);
            if (upper - nearest.distance <= effectiveTolerance) {
                return result(EpaState::converged, nearest, upper);
            }
            if (iteration == maxExpansions || contains(vertices_, point) || !expand(point)) {
                return result(EpaState::unresolved, nearest, upper);
            }
        }
        throw std::logic_error("unreachable EPA iteration guard");
    }

private:
    explicit Hull(std::vector<Vec> seed) : vertices_(std::move(seed)) {}

    std::vector<Vec> vertices_;
    std::vector<Face> faces_;
    Topology topology_{};
    int expansions_ = 0;

    bool expand(Vec point) {
        std::vector<Edge> horizon;
        std::vector<Face> kept;
        for (const Face& face : faces_) {
            if (isVisible(face, point)) {
                addBoundary(horizon, face);
            } else {
                kept.push_back(face);
            }
        }
        if (!isSingleLoop(horizon)) {
            return false;
        }
        int tip = static_cast<int>(vertices_.size());
        vertices_.push_back(point);
        if (!completeExpansion(horizon, kept, tip)) {
            vertices_.pop_back();
            return false;
        }
        expansions_++;
        return true;
    }

    bool isVisible(const Face& face, Vec point) const {
        return orient3(vertices_[face.first], vertices_[face.second], vertices_[face.third], point) > 0;
    }

    bool completeExpansion(const std::vector<Edge>& horizon, std::vector<Face>& kept, int tip) {
        for (Edge edge : horizon) {
            std::optional<Face> added = face(edge.from, edge.to, tip);
            if (!added || !std::isfinite(added->distance) || added->distance <= 0) {
                return false;
            }
            kept.push_back(*added);
        }
        std::optional<Topology> candidate = verifyTopology(kept);
        if (!candidate) {
            return false;
        }
        topology_ = *candidate;
        faces_ = std::move(kept);
        return true;
    }

    std::optional<Face> outwardFace(int first, int second, int third) const {
        std::optional<Face> value = face(first, second, third);
        if (!value) {
            return {};
        }
        if (value->distance < 0) {
            return face(first, third, second);
        }
        return value;
    }

    std::optional<Face> face(int first, int second, int third) const {
        Vec anchor = vertices_[first];
        std::optional<Vec> unit = scaledCrossUnit(anchor, vertices_[second], vertices_[third]);
        if (!unit) {
            return {};
        }
        double dist = unit->dot(anchor);
        if (!std::isfinite(dist)) {
            return {};
        }
        return Face{first, second, third, *unit, dist};
    }

    EpaResult result(EpaState state, Face face, double upper) const {
        return {state, face.distance, upper, face.normal,
                expansions_, topology_.vertices, topology_.edges, topology_.faces};
    }
};

}

EpaResult penetration(const Support& support, const GjkResult& gjk, double tolerance) {
    if (!support) {
        throw std::invalid_argument("null support");
    }
    if (!(tolerance > 0) || !std::isfinite(tolerance)) {
        throw std::invalid_argument("invalid penetration tolerance");
    }
    if (!std::isfinite(gjk.lowerBound)) {
        throw std::invalid_argument("non-finite gjk lower bound");
    }
    for (const Vec& vertex : gjk.simplex) {
        if (!isFinite(vertex)) {
            throw std::invalid_argument("non-finite gjk simplex");
        }
    }
    if (gjk.lowerBound > 0) {
        return {EpaState::separated, 0, 0, gjk.normal, 0, 0, 0, 0};
    }
    std::vector<Vec> tetrahedron = seed(support, gjk.simplex);
    if (tetrahedron.empty()) {
        return {EpaState::noInteriorSeed, 0, infinity, {}, 0, 0, 0, 0};
    }
    std::optional<Hull> hull = Hull::create(std::move(tetrahedron));
    if (!hull) {
        return {EpaState::noInteriorSeed, 0, infinity, {}, 0, 0, 0, 0};
    }
    return hull->refine(support, tolerance);
}

}
