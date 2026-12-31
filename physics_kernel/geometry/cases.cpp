#include "geometry.hpp"

#include <cmath>
#include <iomanip>
#include <iostream>
#include <stdexcept>
#include <string_view>
#include <utility>

namespace pg = phase10::geometry;
namespace {

constexpr pg::Vec axisZ{0, 0, 1};
constexpr double gjkTolerance = 4e-13;
constexpr double clearance = 1e-11;

struct Case {
    pg::Shape first;
    pg::Shape second;
    pg::Vec firstOrigin{};
    pg::Vec secondOrigin{};
    pg::Vec velocity{};
    pg::Vec axis = axisZ;
    double angle = 0;
    double angularSpeed = 0;
    bool penetration = false;
};

pg::Shape capsule(double halfSegment, double radius) {
    return pg::Shape::capsule({0, -halfSegment, 0}, {0, halfSegment, 0}, radius);
}

pg::Shape boxHull(double halfX, double halfY, double halfZ) {
    std::vector<pg::Vec> corners;
    for (int x = 1; x >= -1; x -= 2) {
        for (int y = 1; y >= -1; y -= 2) {
            for (int z = 1; z >= -1; z -= 2) {
                corners.push_back({x * halfX, y * halfY, z * halfZ});
            }
        }
    }
    return pg::Shape::hull(std::move(corners));
}

Case boxesOverlap(double depth, double offset) {
    Case result{pg::Shape::box({1, 1, 1}), boxHull(.5, .8, .7)};
    result.secondOrigin = {1.5 - depth, offset, .1};
    result.penetration = true;
    return result;
}

Case coplanar(double gap, double offset) {
    auto face = pg::Shape::hull({{}, {-1, -1, 0}, {1, -1, 0}, {1, 1, 0}, {-1, 1, 0}, {1, 1, 0}});
    auto line = pg::Shape::hull({{-.6, 0, 0}, {.6, 0, 0}});
    return {std::move(face), std::move(line), {}, {offset, 0, gap}};
}

Case parallelCapsules(double gap, double offset) {
    Case result{capsule(.75, .375), capsule(.5, .525), {}, {.9 + gap, offset, 0}};
    result.penetration = gap < 0;
    return result;
}

Case rotor(double wallMin, double angularSpeed, double halfLength, pg::Shape shape) {
    Case result{std::move(shape), pg::Shape::box({.5, 4, 4}), {}, {wallMin + .5, 0, 0}};
    result.angularSpeed = angularSpeed;
    if (halfLength > 1.2) {
        result.velocity = {1000, 0, 0};
    }
    return result;
}

Case boxCapsuleOverlap(double depth, double angle) {
    Case result{pg::Shape::box({.8, 1.2, .6}), capsule(.5, .3), {}, {0, 0, .9 - depth}};
    result.angle = angle;
    result.penetration = true;
    return result;
}

Case capsuleOctahedron(double separation, double angle) {
    auto hull = pg::Shape::hull({{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}});
    Case result{std::move(hull), capsule(.5, .2), {}, {1.2 + separation, 0, 0}};
    result.axis = pg::axisX;
    result.angle = angle;
    return result;
}

Case fixture(int scenario, double parameter, double variation, double extent) {
    switch (scenario) {
        case 0:
            return {pg::Shape::box({1, 1, 1}), pg::Shape::box({1, 1, 1}), {}, {2 + parameter, variation, 0}};
        case 1:
            return boxesOverlap(parameter, variation);
        case 2:
            return coplanar(parameter, variation);
        case 3:
            return parallelCapsules(parameter, variation);
        case 4:
            return {pg::Shape::box({1, 1, 1}), boxHull(.5, .8, .7),
                    {parameter, variation, 0}, {}, {-1000, 0, 0}};
        case 5:
            return rotor(parameter, variation, extent, pg::Shape::box({.25, extent, .35}));
        case 6:
            return boxCapsuleOverlap(parameter, variation);
        case 7:
            return {capsule(0, .5), capsule(0, .5), {-parameter, variation, 0}, {}, {1000, 0, 0}};
        case 8:
            return rotor(parameter, variation, extent, capsule(extent, .2));
        case 9:
            return capsuleOctahedron(parameter, variation);
        default:
            throw std::invalid_argument("unknown fixture");
    }
}

void compute(const Case& testCase) {
    pg::Motion first{testCase.first, testCase.firstOrigin, testCase.velocity,
                     testCase.axis, testCase.angle, testCase.angularSpeed};
    pg::Motion second{testCase.second, testCase.secondOrigin};
    pg::Support support = pg::difference(first, second, 0);
    pg::GjkResult gap = pg::distance(support, gjkTolerance);
    pg::ContactInterval interval = pg::bracketedContact(first, second, 1, clearance, gjkTolerance, 7e-10);
    pg::CcdResult contact = interval.advance;
    double witness = -1;
    if (std::isfinite(interval.confirmedBy)) {
        witness = interval.confirmedBy;
    }
    std::cout << static_cast<int>(gap.state) << ' ' << gap.distance << ' ' << gap.lowerBound
              << ' ' << static_cast<int>(contact.state) << ' ' << contact.time << ' ' << contact.iterations
              << ' ' << witness;
    if (!testCase.penetration) {
        std::cout << " -1 0 0 0 0 0 0 0\n";
        return;
    }
    pg::EpaResult epa = pg::penetration(support, gap, 5e-8);
    int euler = epa.vertexCount - epa.edgeCount + epa.faceCount;
    std::cout << ' ' << static_cast<int>(epa.state) << ' ' << epa.lowerDepth << ' ' << epa.upperDepth
              << ' ' << epa.normal.norm() << ' ' << euler
              << ' ' << epa.normal.x << ' ' << epa.normal.y << ' ' << epa.normal.z << '\n';
}
int orientations() {
    std::array<pg::Vec, 4> points;
    while (std::cin >> points[0].x >> points[0].y >> points[0].z) {
        for (std::size_t index = 1; index < points.size(); index++) {
            if (!(std::cin >> points[index].x >> points[index].y >> points[index].z)) {
                return 1;
            }
        }
        for (const pg::Vec& point : points) {
            if (!pg::isFinite(point)) {
                std::cerr << "non-finite orientation point\n";
                return 1;
            }
        }
        std::cout << pg::orient3(points[0], points[1], points[2], points[3]) << '\n';
    }
    if (!std::cin.eof()) {
        return 1;
    }
    return 0;
}
}

int main(int argc, const char* argv[]) {
    std::ios::sync_with_stdio(false);
    std::cin.tie(nullptr);
    std::cout << std::setprecision(17);
    try {
        if (argc > 1 && std::string_view(argv[1]) == "--orient") {
            return orientations();
        }
        int scenario;
        double parameter;
        double variation;
        double extent;
        while (std::cin >> scenario >> parameter >> variation >> extent) {
            if (!std::isfinite(parameter) || !std::isfinite(variation) || !std::isfinite(extent)) {
                std::cerr << "non-finite input parameter\n";
                return 1;
            }
            compute(fixture(scenario, parameter, variation, extent));
        }
        if (!std::cin.eof()) {
            return 1;
        }
        return 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
