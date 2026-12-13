"""Render all available real-map observations and independently verified route witnesses."""

import argparse
from collections import defaultdict
from hashlib import sha256
import json
import math
from pathlib import Path
from xml.etree import ElementTree as xml

from p10_navigation_maps import NS, label, node, perimeter


INK = "#12304d"
PAGE = "#ffffff"
PASSABLE = "#7bd5c7"
DEEP = "#265475"
DRY = "#f9f5df"
ROUTE = "#c25513"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zones", required=True, type=Path)
    parser.add_argument("--verification", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    data_blob = args.zones.read_bytes()
    results = json.loads(args.verification.read_bytes())
    if sha256(data_blob).hexdigest() != results["datasetSha256"]:
        raise ValueError("Source resource and verifier dataset hashes do not match")
    data = json.loads(data_blob)
    by_map = defaultdict(list)
    for row in data["zones"]:
        by_map[row["map"]].append(row)
    overview(args.output / "real23_nav_cdt_overview.svg", by_map, results)
    rescued(args.output / "real23_adaptive_routes.svg", results)


def root_svg(width, height):
    return xml.Element("svg", {"xmlns": NS, "viewBox": f"0 0 {width} {height}",
                               "width": str(width), "height": str(height),
                               "font-family": "DejaVu Sans, sans-serif"})


def overview(path, by_map, results):
    columns = 4
    rows = math.ceil(results["maps"] / columns)
    width, height = 1240, 122 + rows * 179
    root = root_svg(width, height)
    node(root, "rect", dict(width=width, height=height, fill=PAGE))
    label(root, 20, 34, "Kritika — real exported water-zone CDT coverage", 26, INK)
    label(root, 20, 60, f"{results['maps']} map IDs / {results['distinctZoneGeometry']} distinct zone datasets"
                       f" / {results['zones']:,} source tiles • missing land is not asserted walkable", 15)
    label(root, 20, 82, "Teal: whole tile wadeable • blue: blocked at coarse scale • "
                       "orange circle: certified adaptive route tile", 14)
    for index, report in enumerate(results["results"]):
        left, top = 20 + (index % columns) * 306, 105 + (index // columns) * 179
        overview_panel(root, by_map[report["map"]], report, left, top)
    xml.ElementTree(root).write(path, encoding="utf-8", xml_declaration=True)


def overview_panel(root, zones, report, left, top):
    xmin = min(zone["polygon"][0][0] for zone in zones)
    zmin = min(zone["polygon"][0][1] for zone in zones)
    xmax = max(zone["polygon"][2][0] for zone in zones)
    zmax = max(zone["polygon"][2][1] for zone in zones)
    scale = min(280 / (xmax - xmin), 120 / (zmax - zmin))

    def transform(point):
        return left + (point[0] - xmin) * scale, top + 148 - (point[1] - zmin) * scale

    label(root, left, top + 15, report["map"], 16, INK)
    for zone in zones:
        color = DEEP
        if max(zone["depth"]) <= zone["limit"]:
            color = PASSABLE
        node(root, "polygon", {"points": perimeter(zone["polygon"], transform), "fill": color})
    witness = report["adaptiveWitness"]
    x, z = transform(witness["route"][0])
    node(root, "circle", dict(cx=x, cy=z, r=5, fill="none", stroke=ROUTE, **{"stroke-width": 2}))
    label(root, left, top + 169, f"zones {len(zones):,} • safe {report['wadeableZoneCenters']:,}"
                                   f" • {witness['resolution']}×{witness['resolution']} witness", 13)


def rescued(path, result):
    first = [report for report in result["results"] if report["wadeableZoneCenters"] == 0]
    reports = first[:3]
    width = max(850, 385 * len(reports) + 28)
    root = root_svg(width, 528)
    node(root, "rect", dict(width=width, height=528, fill=PAGE))
    label(root, 28, 34, "Adaptive routing on maps with no wholly wadeable parent tile", 25, INK)
    label(root, 28, 61, "Sand: dry • teal: shallow • blue: deep • orange: positive-radius path • "
                       "plum: corridor funnel", 14)
    for index, report in enumerate(reports):
        adaptive_panel(root, report, 28 + 385 * index)
    xml.ElementTree(root).write(path, encoding="utf-8", xml_declaration=True)


def adaptive_panel(root, report, left):
    witness = report["adaptiveWitness"]
    xmin, zmin, xmax, zmax = witness["sourceTile"]
    scale = min(318 / (xmax - xmin), 318 / (zmax - zmin))

    def transform(point):
        return left + (point[0] - xmin) * scale, 105 + (zmax - point[1]) * scale

    label(root, left, 89, report["map"], 19, INK)
    plot_cells(root, witness, transform)
    plot_witness(root, witness, transform)
    label(root, left, 453, f"Parent SW x,z: {xmin:.3f}, {zmin:.3f}")
    label(root, left, 475, f"radius {witness['radius']:.5f} • wetted units {witness['wettedWorldUnits']:.5f}")
    label(root, left, 497, f"Depths {witness['startDepthBounds'][1]:.6f} / "
                           f"{witness['finishDepthBounds'][1]:.6f} (max 1.2)")


def plot_cells(root, witness, transform):
    count = witness["resolution"]
    axis_x, axis_z = witness["axisX"], witness["axisZ"]
    for index, depth in enumerate(witness["upperDepthGrid"]):
        row, column = divmod(index, count)
        x, z = axis_x[column], axis_z[row]
        next_x, next_z = axis_x[column + 1], axis_z[row + 1]
        low, high = (x, z), (next_x, next_z)
        right, left = (next_x, z), (x, next_z)
        color = cell_color(depth)
        paint_triangle(root, (low, right, high), color, transform)
        paint_triangle(root, (low, high, left), color, transform)


def cell_color(depth):
    if depth > 1.2:
        return DEEP
    if depth > 0:
        return PASSABLE
    return DRY


def paint_triangle(root, points, color, transform):
    node(root, "polygon", {"points": perimeter(points, transform), "fill": color,
                           "stroke": "#96afbd", "stroke-width": 0.4})


def plot_witness(root, witness, transform):
    for key, color, stroke, dashes in (("route", ROUTE, 5, "0"), ("funnel", "#8c2d71", 2.5, "2 4")):
        node(root, "polyline", {"points": perimeter(witness[key], transform), "fill": "none",
                              "stroke": color, "stroke-width": stroke, "stroke-dasharray": dashes})
    for endpoint in (witness["route"][0], witness["route"][-1]):
        x, z = transform(endpoint)
        node(root, "circle", dict(cx=x, cy=z, r=4, fill=PAGE, stroke=ROUTE, **{"stroke-width": 2}))


if __name__ == "__main__":
    main()
