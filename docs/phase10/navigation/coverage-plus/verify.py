"""Verify the Java route witnesses against source values using exact binary64 rationals."""

import argparse
from collections import Counter
from fractions import Fraction
from hashlib import sha256
import json
import math
from pathlib import Path


def parse_routes(path):
    records, missing, current = [], [], None
    for row in path.read_text().splitlines():
        kind, *fields = row.split()
        if kind == "missing":
            missing.append(fields[0])
            continue
        if kind == "map":
            current = parse_map(fields)
            records.append(current)
            continue
        append_detail(current, kind, fields)
    return records, missing


def append_detail(current, kind, fields):
    if kind == "cell":
        current["cells"].append(parse_cell(fields))
        return
    targets = {"point": "route", "optimum": "homogeneousPath"}
    if kind not in targets:
        raise ValueError(f"Unrecognized witness row: {kind}")
    current[targets[kind]].append(list(map(float, fields)))


def parse_map(fields):
    name, source_count, divisions, cells, radius, length, homogeneous, direct = fields
    return dict(name=name, sourceZones=int(source_count), subdivisions=int(divisions), cellCount=int(cells),
                radius=float(radius), centerlineLength=float(length), homogeneousPointLength=float(homogeneous),
                directEuclideanLowerBound=float(direct), cells=[], route=[], homogeneousPath=[])


def parse_cell(fields):
    numbers = list(map(float, fields))
    return dict(bounds=numbers[:4], sourceBounds=numbers[4:8], certifiedUpperDepth=numbers[8],
                drag=numbers[9], tileLimit=numbers[10])


def source_index(data):
    index = {}
    for zone in data["zones"]:
        coordinates = tuple(zone["polygon"][0] + zone["polygon"][2])
        key = zone["map"], coordinates
        if key in index:
            raise ValueError(f"Overlapping source-cell key: {key}")
        index[key] = zone
    return index


def q(values):
    return tuple(map(Fraction, values))


def contains(bounds, point):
    x, z = point
    left, bottom, right, top = bounds
    return left <= x <= right and bottom <= z <= top


def depth_at(world, bounds, depths):
    x, z = world
    left, bottom, right, top = bounds
    horizontal = (x - left) / (right - left)
    vertical = (z - bottom) / (top - bottom)
    south = depths[0] + horizontal * (depths[1] - depths[0])
    north = depths[3] + horizontal * (depths[2] - depths[3])
    return south + vertical * (north - south)


def verify_cell(record, cell, source, waypoints):
    original = source[record["name"], tuple(cell["sourceBounds"])]
    parent, bounds = q(cell["sourceBounds"]), q(cell["bounds"])
    if cell["drag"] != original["drag"] or cell["tileLimit"] != original["limit"]:
        raise ValueError("Cell trait was not inherited from the observations")
    depths = q(original["depth"])
    corners = vertices(bounds)
    ceiling = Fraction(cell["certifiedUpperDepth"])
    if not all(contains(parent, corner) for corner in corners):
        raise ValueError("Derived footprint lies outside its source tile")
    if ceiling > min(Fraction(1.2), Fraction(original["limit"])):
        raise ValueError("Cell ceiling exceeds the actual wading policy")
    if any(depth_at(corner, parent, depths) > ceiling for corner in corners):
        raise ValueError("Cell ceiling underestimates source bilinear depth")
    return integrate(waypoints, bounds, parent, depths, Fraction(original["drag"]), ceiling)


def vertices(bounds):
    left, bottom, right, top = bounds
    return [(left, bottom), (right, bottom), (right, top), (left, top)]


def integrate(waypoints, bounds, parent, depths, drag, ceiling):
    if not all(contains(bounds, point) for point in waypoints):
        raise ValueError("Route segment endpoints are outside their claimed subcell")
    lengths = wet = actual = upper = Fraction(0)
    values = [depth_at(point, parent, depths) for point in waypoints]
    for index, (start, finish) in enumerate(zip(waypoints, waypoints[1:])):
        length = axial_distance(start, finish)
        wet_fraction, depth_integral = positive_linear(values[index], values[index + 1])
        lengths += length
        wet += length * wet_fraction
        actual += length * (1 + drag * depth_integral) / 4
        upper += length * (1 + drag * ceiling) / 4
    return lengths, wet, actual, upper


def axial_distance(start, finish):
    length_x = abs(start[0] - finish[0])
    length_z = abs(start[1] - finish[1])
    if length_x and length_z:
        raise ValueError("Exact time integration requires an axial segment")
    return length_x + length_z


def positive_linear(first, second):
    if first <= 0 and second <= 0:
        return Fraction(0), Fraction(0)
    if min(first, second) >= 0:
        return Fraction(1), (first + second) / 2
    above, below = max(first, second), min(first, second)
    wet_fraction = above / (above - below)
    return wet_fraction, above * wet_fraction / 2


def independent_radius(route, cells, radius):
    ownership = Counter()
    for cell in cells:
        corners = vertices(q(cell["bounds"]))
        for first, second in zip(corners, corners[1:] + corners[:1]):
            edge = tuple(sorted((first, second)))
            ownership[edge] += 1
    if max(ownership.values()) > 2:
        raise ValueError("Nonmanifold witness cell edge")
    walls = [edge for edge, owners in ownership.items() if owners == 1]
    smallest = min(distance_square((first, second), wall)
                   for first, second in zip(route, route[1:]) for wall in walls)
    if smallest < Fraction(radius) ** 2:
        raise ValueError("Independent exact swept radius failed")
    return len(walls), math.sqrt(float(smallest))


def distance_square(first, second):
    xgap = axis_gap(first, second, 0)
    zgap = axis_gap(first, second, 1)
    return xgap * xgap + zgap * zgap


def axis_gap(first, second, axis):
    first_low, first_high = sorted((first[0][axis], first[1][axis]))
    second_low, second_high = sorted((second[0][axis], second[1][axis]))
    return max(Fraction(0), first_low - second_high, second_low - first_high)


def audit(record, source, previous):
    cells = record["cells"]
    points = [q(point) for point in record["route"]]
    if len(cells) != record["cellCount"] or len(points) != 2 * len(cells) - 1:
        raise ValueError("Cell or path point count differs from the Java witness")
    length = wet = actual = upper = Fraction(0)
    for i, cell in enumerate(cells):
        local = points[max(0, 2 * i - 1):min(len(points), 2 * i + 2)]
        distance, wetted, time, conservative = verify_cell(record, cell, source, local)
        length += distance
        wet += wetted
        actual += time
        upper += conservative
    wall_count, minimum_clearance = independent_radius(points, cells, record["radius"])
    previous_length = math.fsum(math.dist(left, right) for left, right in zip(previous, previous[1:]))
    if float(length) <= previous_length or abs(float(length) - record["centerlineLength"]) > 1e-10:
        raise ValueError("Witness was not longer than previous micro-route or lengths failed to reconcile")
    euclidean_lower = exact_euclidean_floor(points[0], points[-1])
    if actual > upper or actual < length / 4 or length < euclidean_lower:
        raise ValueError("Continuous depth cost violates a proven bound")
    record.update(sourceCellsCrossed=len({tuple(cell["sourceBounds"]) for cell in cells}),
                  witnessObstacles=wall_count, minimumClearance=minimum_clearance, wetDistance=float(wet),
                  dryDistance=float(length - wet), exactSourceTime=float(actual),
                  conservativeUpperTime=float(upper), analyticTimeLowerBound=float(euclidean_lower / 4),
                  modelPointOptimumTime=record["homogeneousPointLength"] / 4,
                  previousMicroRouteLength=previous_length, broadeningRatio=float(length) / previous_length,
                  homogeneousPathExcess=record["centerlineLength"] - record["homogeneousPointLength"])


def exact_euclidean_floor(start, finish):
    scale = 10**12
    squared = sum((left - right) ** 2 for left, right in zip(start, finish))
    lower_integer = math.isqrt(squared.numerator * scale**2 // squared.denominator)
    return Fraction(lower_integer, scale)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zones", required=True, type=Path)
    parser.add_argument("--previous", required=True, type=Path)
    parser.add_argument("--raw", required=True, type=Path)
    parser.add_argument("--result", required=True, type=Path)
    args = parser.parse_args()
    zone_bytes = args.zones.read_bytes()
    fingerprint = sha256(zone_bytes).hexdigest()
    source = source_index(json.loads(zone_bytes))
    previous = json.loads(args.previous.read_bytes())
    if previous["datasetSha256"] != fingerprint:
        raise ValueError("The small-window run did not use the same source bytes")
    previous_routes = {row["map"]: row["adaptiveWitness"]["route"] for row in previous["results"]}
    records, missing = parse_routes(args.raw)
    for record in records:
        audit(record, source, previous_routes[record["name"]])
    write(args.result, records, missing, fingerprint, previous)


def write(path, records, missing, fingerprint, previous):
    mixed = sum(row["dryDistance"] > 0 and row["wetDistance"] > 0 for row in records)
    output = dict(datasetSha256=fingerprint, mapsExpected=previous["maps"], mapsCertified=len(records),
                  missing=missing, distinctSourceGeometry=previous["distinctZoneGeometry"],
                  mixedDryWetWitnesses=mixed, testedSourceZones=sum(row["sourceZones"] for row in records),
                  independentRadiusAndBilinear=True, records=records)
    path.write_text(json.dumps(output, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
