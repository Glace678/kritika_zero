#pragma once

#include <array>
#include <cmath>
#include <functional>
#include <limits>
#include <type_traits>
#include <vector>

namespace phase10::geometry {

struct Vec {
    double x = 0;
    double y = 0;
    double z = 0;

    Vec operator+(Vec other) const;
    Vec operator-(Vec other) const;
    Vec operator*(double scalar) const;
    double dot(Vec other) const;
    Vec cross(Vec other) const;
    double squared() const;
    double norm() const;
    Vec unit() const;
    double axis(int index) const;
};

inline constexpr Vec axisX{1, 0, 0};
inline constexpr double infinity = std::numeric_limits<double>::infinity();

inline bool isFinite(Vec value) {
    return std::isfinite(value.x) && std::isfinite(value.y) && std::isfinite(value.z);
}

struct Shape {
    enum class Kind { box, capsule, hull };

    Kind kind;
    Vec first;
    Vec second;
    double thickness;
    std::vector<Vec> points;

    static Shape box(Vec halfExtent);
    static Shape capsule(Vec start, Vec end, double radius);
    static Shape hull(std::vector<Vec> vertices);
    Vec support(Vec direction) const;
    double radius() const;
};

struct Motion {
    const Shape& shape;
    Vec origin;
    Vec velocity = {};
    Vec axis = axisX;
    double angle = 0;
    double angularSpeed = 0;

    Vec offsetSupport(Vec direction, double time) const;
};

using Support = std::function<Vec(Vec)>;
// Borrowed Shape objects must outlive the returned support oracle.
Support difference(const Motion& first, const Motion& second, double time);

enum class GjkState { separated, nearOrIntersecting, unresolved };

struct GjkResult {
    GjkState state;
    double distance;
    double lowerBound;
    Vec normal;
    std::vector<Vec> simplex;
    int iterations;
};

int orient3(Vec anchor, Vec second, Vec third, Vec probe);
bool containsOriginStrictly(Vec anchor, Vec second, Vec third, Vec fourth);
double interiorMargin(Vec anchor, Vec second, Vec third, Vec fourth);
GjkResult distance(const Support& support, double tolerance);

enum class EpaState { converged, separated, noInteriorSeed, unresolved };

struct EpaResult {
    EpaState state;
    double lowerDepth;
    double upperDepth;
    Vec normal;
    int expansions;
    int vertexCount;
    int edgeCount;
    int faceCount;
};

EpaResult penetration(const Support& support, const GjkResult& gjk, double tolerance);

enum class CcdState { contact, clear, potentialContact };

struct CcdResult {
    CcdState state;
    double time;
    double distance;
    int iterations;
};

CcdResult firstContact(const Motion& first, const Motion& second, double duration,
                       double clearance, double distanceTolerance);

struct ContactInterval {
    CcdResult advance;
    double confirmedBy;
};

ContactInterval bracketedContact(const Motion& first, const Motion& second, double duration,
                                 double clearance, double distanceTolerance, double timeTolerance);

struct Sweep {
    Vec origin;
    Vec velocity;
    Vec halfExtent;
    double duration;
};

struct Bounds {
    Vec min;
    Vec max;
    Bounds merge(const Bounds& other) const;
    double area() const;
    double centroid(int axis) const;
    double entryTime(const Sweep& sweep, double limit) const;
};

struct Hit {
    int id;
    double time;
    int nodeTests;
    int primitiveTests;
};

static_assert(std::numeric_limits<double>::is_iec559, "IEEE-754 binary64 required");
static_assert(sizeof(double) == 8, "64-bit double required");
static_assert(sizeof(Vec) == 24 && alignof(Vec) == 8, "Vec ABI layout mismatch");
static_assert(std::is_standard_layout_v<Vec> && std::is_trivially_copyable_v<Vec>,
              "Vec must be standard-layout and trivially copyable");
static_assert(sizeof(Bounds) == 48 && alignof(Bounds) == 8, "Bounds ABI layout mismatch");
static_assert(std::is_standard_layout_v<Bounds> && std::is_trivially_copyable_v<Bounds>,
              "Bounds must be standard-layout and trivially copyable");
static_assert(sizeof(Sweep) == 80 && alignof(Sweep) == 8, "Sweep ABI layout mismatch");
static_assert(std::is_standard_layout_v<Sweep> && std::is_trivially_copyable_v<Sweep>,
              "Sweep must be standard-layout and trivially copyable");
static_assert(std::is_standard_layout_v<Hit> && std::is_trivially_copyable_v<Hit>,
              "Hit must be standard-layout and trivially copyable");

class SahBvh {
public:
    explicit SahBvh(const std::vector<Bounds>& bounds);
    struct Entry {
        int node;
        double time;
    };
    using Workspace = std::vector<Entry>;
    Workspace workspace() const;
    Hit nearest(const Sweep& sweep, Workspace& workspace) const;
    Hit nearestLinear(const Sweep& sweep) const;

private:
    struct Primitive {
        int id;
        Bounds bounds;
    };
    struct Node {
        int start;
        int end;
        Bounds bounds;
        int left = -1;
        int right = -1;
    };
    struct Split {
        int axis = -1;
        int bin = -1;
        double min = 0;
        double span = 0;
        double cost = infinity;
    };

    std::vector<Primitive> primitives_;
    std::vector<Node> nodes_;
    void build();
    void splitNode(int nodeIndex, std::vector<int>& pending);
    Bounds computeBounds(int start, int end) const;
    Split bestSplit(const Node& node, int axis) const;
    int partition(const Node& node, const Split& split);
    void scan(int start, int end, const Sweep& sweep, Hit& hit) const;
};

}
