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

std::vector<Vec> seedDirections(const std::vector<Vec>& simplex) {
    std::vector<Vec> directions;
    if (simplex.size() >= 3) {
        Vec anchor = simplex.front();
        Vec normal = (simplex[1] - anchor).cross(simplex[2] - anchor);
        if (normal.squared() > 0) {
            directions.push_back(normal);
            directions.push_back(normal * -1);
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

std::vector<Vec> seed(const Support& support, const std::vector<Vec>& simplex) {
    std::vector<Vec> vertices(simplex);
    std::vector<Vec> found = tetraWithNewTip(vertices);
    if (!found.empty()) {
        return found;
    }
    for (Vec direction : seedDirections(simplex)) {
        Vec corner = support(direction);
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
    explicit Hull(std::vector<Vec> seed) : vertices_(std::move(seed)) {
        faces_ = {outwardFace(0, 1, 2), outwardFace(0, 1, 3), outwardFace(0, 2, 3), outwardFace(1, 2, 3)};
        topology_ = verifyTopology(faces_).value();
    }

    EpaResult refine(const Support& support, double tolerance) {
        constexpr int maxExpansions = 256;
        for (int iteration = 0; iteration <= maxExpansions; iteration++) {
            auto lessDistance = [](const Face& first, const Face& second) {
                return first.distance < second.distance;
            };
            Face nearest = *std::min_element(faces_.begin(), faces_.end(), lessDistance);
            Vec point = support(nearest.normal);
            double upper = std::max(nearest.distance, point.dot(nearest.normal));
            if (upper - nearest.distance <= tolerance) {
                return result(EpaState::converged, nearest, upper);
            }
            if (iteration == maxExpansions || contains(vertices_, point) || !expand(point)) {
                return result(EpaState::unresolved, nearest, upper);
            }
        }
        throw std::logic_error("unreachable EPA iteration guard");
    }

private:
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
            if (!added || added->distance <= 0) {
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

    Face outwardFace(int first, int second, int third) const {
        Face value = face(first, second, third).value();
        if (value.distance < 0) {
            return face(first, third, second).value();
        }
        return value;
    }

    std::optional<Face> face(int first, int second, int third) const {
        Vec anchor = vertices_[first];
        Vec normal = (vertices_[second] - anchor).cross(vertices_[third] - anchor);
        if (!(normal.squared() > 0)) {
            return {};
        }
        Vec unit = normal.unit();
        return Face{first, second, third, unit, unit.dot(anchor)};
    }

    EpaResult result(EpaState state, Face face, double upper) const {
        return {state, face.distance, upper, face.normal,
                expansions_, topology_.vertices, topology_.edges, topology_.faces};
    }
};

}

EpaResult penetration(const Support& support, const GjkResult& gjk, double tolerance) {
    if (!(tolerance > 0) || !std::isfinite(tolerance)) {
        throw std::invalid_argument("invalid penetration tolerance");
    }
    if (gjk.lowerBound > 0) {
        return {EpaState::separated, 0, 0, gjk.normal, 0, 0, 0, 0};
    }
    std::vector<Vec> tetrahedron = seed(support, gjk.simplex);
    if (tetrahedron.empty()) {
        return {EpaState::noInteriorSeed, 0, infinity, {}, 0, 0, 0, 0};
    }
    Hull hull(std::move(tetrahedron));
    return hull.refine(support, tolerance);
}

}
