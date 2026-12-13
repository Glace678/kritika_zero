"""Validate original FE126 terrain windows without writing the map files or game DB."""

import argparse
from collections import defaultdict, deque
from hashlib import sha256
import json
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree as xml


MAX_DEPTH = 1.2
WINDOW_EDGE = 9
STEP_XZ = ((-1, 0), (1, 0), (0, -1), (0, 1))
NS = "http://www.w3.org/2000/svg"


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def available_originals(index, original_dir):
    by_hash = defaultdict(list)
    for path in sorted(original_dir.rglob("*.exportedmap")):
        by_hash[digest(path)].append(path)
    return {Path(entry["path"]).stem: by_hash[entry["sha256"]][0] for entry in index
            if entry["sha256"] in by_hash}


def raw_depths(source_map, dx, dz):
    """Maximum sampled corner depth bounds a cell's bilinear depth everywhere."""
    result = {}
    for pool in source_map.pools():
        polygon = pool["polygon"]
        if len(polygon) != 4:
            raise ValueError("Expected validated grid-aligned water source quad")
        x, z = polygon[0]
        cell = round(x / dx), round(z / dz)
        corners = tuple(source_map.depth(px, pz, pool["y"]) for px, pz in polygon)
        result.setdefault(cell, []).append((polygon, corners, pool["y"]))
    return result


def verify_zone_overlay(rows, native, dx, dz):
    for row in rows:
        world_x, world_z = row["polygon"][0]
        cell = round(world_x / dx), round(world_z / dz)
        matches = native.get(cell, ())
        expected = row["polygon"], tuple(row["depth"]), row["surfaceY"]
        if expected not in matches:
            raise ValueError(f"Indexed zone differs from original pool/heightfield: {row['map']} {cell}")
    return len(rows)


def conservative_grid(native):
    return {cell: max(0.0, max(max(corners) for _, corners, _ in layers))
            for cell, layers in native.items()}


def window_tiles(depths, center, width, height):
    x0 = max(0, min(width - WINDOW_EDGE, center[0] - WINDOW_EDGE // 2))
    z0 = max(0, min(height - WINDOW_EDGE, center[1] - WINDOW_EDGE // 2))
    tiles = {(x, z): depths.get((x0 + x, z0 + z), 0.0)
             for z in range(WINDOW_EDGE) for x in range(WINDOW_EDGE)}
    return x0, z0, tiles


def flood(start, passable):
    reached = {start: 0}
    queue = deque([start])
    while queue:
        x, z = queue.popleft()
        for dx, dz in STEP_XZ:
            adjacent = x + dx, z + dz
            if adjacent in passable and adjacent not in reached:
                reached[adjacent] = reached[x, z] + 1
                queue.append(adjacent)
    return reached


def endpoints(tiles):
    passable = {cell for cell, depth in tiles.items() if depth <= MAX_DEPTH}
    dry = [cell for cell in sorted(passable) if tiles[cell] == 0]
    choices = []
    for start in dry:
        distances = flood(start, passable)
        for finish in dry:
            if finish <= start or distances.get(finish, 0) < 8:
                continue
            straight = abs(finish[0] - start[0]) + abs(finish[1] - start[1])
            choices.append((distances[finish] - straight, straight, start, finish))
    if not choices:
        return None
    _, _, start, finish = max(choices)
    return start, finish


def rank_window(tiles):
    usable_wet = sum(0 < depth <= MAX_DEPTH for depth in tiles.values())
    blocked = sum(depth > MAX_DEPTH for depth in tiles.values())
    dry = sum(depth == 0 for depth in tiles.values())
    return min(usable_wet, 10), min(blocked, 24), dry


def choose_window(native, width, height):
    conservative = conservative_grid(native)
    candidates = {}
    for center, depth in conservative.items():
        if 0 < depth <= MAX_DEPTH:
            x0, z0, tiles = window_tiles(conservative, center, width, height)
            candidates[x0, z0] = tiles
    ordered = sorted(candidates.items(), key=lambda item: rank_window(item[1]), reverse=True)
    for (x0, z0), tiles in ordered:
        choices = endpoints(tiles)
        if choices is not None:
            return x0, z0, tiles, choices
    raise ValueError("No connected wet/dry terrain window satisfying fixture criteria")


def write_fixture(path, name, spacing, tiles, choices):
    (start_x, start_z), (finish_x, finish_z) = choices
    width = height = WINDOW_EDGE
    tile_x, tile_z = spacing
    header = f"{name} {width} {height} {tile_x} {tile_z} {start_x} {start_z} {finish_x} {finish_z}"
    rows = []
    for z in range(height):
        rows.append(" ".join(str(tiles[x, z]) for x in range(width)))
    path.write_text("\n".join([header, *rows]) + "\n", encoding="ascii")


def verify_map(name, path, parser, rows, arguments):
    source_map = parser(path.read_bytes())
    width, height, dx, dz, _ = source_map.terrain()
    native = raw_depths(source_map, dx, dz)
    overlay_count = verify_zone_overlay(rows, native, dx, dz)
    x0, z0, tiles, choices = choose_window(native, width - 1, height - 1)
    fixture = arguments.scratch / f"{name}.input.txt"
    result = arguments.scratch / f"{name}.route.txt"
    write_fixture(fixture, name, (dx, dz), tiles, choices)
    subprocess.run([arguments.java, "-Xmx384m", "-cp", str(arguments.classes),
                    "Phase10NavigationMapRegression", str(fixture), str(result)], check=True)
    output = parse_result(result)
    return dict(name=name, sourceSha256=digest(path), originalPoolCells=len(native),
                verifiedNavZones=overlay_count,
                patchOriginGridXZ=[x0, z0], patchOriginWorldXZ=[x0 * dx, z0 * dz], tileWorldXZ=[dx, dz],
                dryCells=sum(depth == 0 for depth in tiles.values()),
                wadeableCells=sum(0 < depth <= MAX_DEPTH for depth in tiles.values()),
                blockedDeepCells=sum(depth > MAX_DEPTH for depth in tiles.values()), **output)


def coordinates(columns):
    values = iter(map(float, columns))
    return [list(pair) for pair in zip(values, values, strict=True)]


def parse_result(path):
    lines = [line.split() for line in path.read_text().splitlines()]
    _, _, width, height, count, milliseconds = lines.pop(0)
    result = dict(width=int(width), height=int(height), faceCount=int(count), buildMs=float(milliseconds),
                  faces=[], pareto=[])
    for kind, *columns in lines:
        if kind == "face":
            result["faces"].append(dict(depth=float(columns[0]), points=coordinates(columns[1:])))
        elif kind == "route":
            result["pareto"].append(dict(timeSeconds=float(columns[0]), wettedWorldUnits=float(columns[1]),
                                         points=coordinates(columns[2:])))
        else:
            result[kind] = coordinates(columns)
    return result


def node(parent, kind, attributes, content=None):
    child = xml.SubElement(parent, kind, {key: str(value) for key, value in attributes.items()})
    child.text = content
    return child


def label(parent, x, y, text, size=14, color="#31445c"):
    return node(parent, "text", dict(x=x, y=y, fill=color, **{"font-size": size}), text)


def perimeter(points, transform):
    return " ".join(f"{x:.4f},{y:.4f}" for x, y in map(transform, points))


def path_length(points):
    return sum(((left[0] - right[0]) ** 2 + (left[1] - right[1]) ** 2) ** 0.5
               for left, right in zip(points, points[1:]))


def draw_panel(parent, record, index, show_routes):
    dx, dz = record["tileWorldXZ"]
    width = record["width"] * dx
    height = record["height"] * dz
    span = max(width, height)
    left = 28 + 385 * index
    top = 122
    scale = 328 / span

    def transform(point):
        return left + scale * point[0], top + scale * (height - point[1])

    label(parent, left, 94, record["name"], 20, "#113151")
    label(parent, left, 113, f"origin x,z = {record['patchOriginWorldXZ'][0]:.3f}, "
                             f"{record['patchOriginWorldXZ'][1]:.3f}")
    draw_faces(parent, record["faces"], transform)
    if show_routes:
        draw_paths(parent, record, transform)
    label(parent, left, 477, f"{record['faceCount']} faces • {record['verifiedNavZones']} source zones")
    label(parent, left, 500, f"dry {record['dryCells']} | wade {record['wadeableCells']} | "
                             f"deep {record['blockedDeepCells']}")
    label(parent, left, 523, f"patch extent {width:.3f} × {height:.3f} world units")
    if show_routes:
        label(parent, left, 546, f"Funnel {path_length(record['funnel']):.3f} • "
                                 f"global homogeneous {path_length(record['homogeneous']):.3f}")


def draw_faces(parent, faces, transform):
    for face in faces:
        color = "#f9f5df"
        if face["depth"] > MAX_DEPTH:
            color = "#174d72"
        elif face["depth"] > 0:
            color = "#81d3c8"
        node(parent, "polygon", {"points": perimeter(face["points"], transform), "fill": color,
                                 "stroke": "#a2b0b9", "stroke-width": 0.45})


def draw_paths(parent, record, transform):
    paths = [(record["pareto"][0]["points"], "#d76a18", 5, "0"),
             (record["funnel"], "#08746a", 4, "8 6"),
             (record["homogeneous"], "#91285a", 2, "2 6")]
    for points, color, width, dashes in paths:
        node(parent, "polyline", {"points": perimeter(points, transform), "fill": "none", "stroke": color,
                                  "stroke-width": width, "stroke-dasharray": dashes, "stroke-linejoin": "round"})
    for point in (record["funnel"][0], record["funnel"][-1]):
        x, y = transform(point)
        node(parent, "circle", dict(cx=x, cy=y, r=5, fill="#fff", stroke="#113151"))


def write_figure(path, records, show_routes):
    width = max(800, 385 * len(records) + 28)
    root = xml.Element("svg", dict(xmlns=NS, width=str(width), height="610", viewBox=f"0 0 {width} 610",
                                   **{"font-family": "DejaVu Sans, sans-serif"}))
    node(root, "rect", dict(width=width, height=610, fill="#ffffff"))
    title = "Real-map corridor routes and point-optimal comparison"
    if not show_routes:
        title = "Original FE126 terrain-water windows: constrained Delaunay"
    label(root, 28, 36, title, 24, "#113151")
    label(root, 28, 62, "9×9 authored terrain-cell windows • object collision not audited")
    for index, record in enumerate(records):
        draw_panel(root, record, index, show_routes)
    if show_routes:
        label(root, 28, 581, "Orange: sampled time-first • teal: funnel • plum: global homogeneous optimum")
    else:
        label(root, 28, 581, "Sand: no water • teal: max modeled depth ≤ 1.2 • blue: depth ceiling exceeded")
    xml.ElementTree(root).write(path, encoding="utf-8", xml_declaration=True)


def main():
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--sources", required=True, type=Path)
    options.add_argument("--zones", required=True, type=Path)
    options.add_argument("--client-tools", required=True, type=Path)
    options.add_argument("--classes", required=True, type=Path)
    options.add_argument("--scratch", required=True, type=Path)
    options.add_argument("--output", required=True, type=Path)
    options.add_argument("--java", default="java")
    arguments = options.parse_args()
    sys.path.insert(0, str(arguments.client_tools))
    from p9_map_water_unlocker import Map

    arguments.scratch.mkdir(parents=True, exist_ok=True)
    data = json.loads(arguments.zones.read_bytes())
    sources = available_originals(data["index"], arguments.sources)
    if not sources:
        raise ValueError("No original FE126 files matched SHA-256 from the water-zone index")
    overlay_rows = defaultdict(list)
    for row in data["zones"]:
        overlay_rows[row["map"]].append(row)
    records = []
    for name, path in sorted(sources.items()):
        records.append(verify_map(name, path, Map, overlay_rows[name], arguments))
    save(arguments, records, data, sources)


def save(arguments, records, data, sources):
    missing = sorted(Path(item["path"]).stem for item in data["index"] if Path(item["path"]).stem not in sources)
    summary = dict(datasetSha256=digest(arguments.zones), sourceMapsAvailable=len(records),
                   indexMaps=len(data["index"]),
                   indexedZones=len(data["zones"]),
                   verifiedAvailableZones=sum(r["verifiedNavZones"] for r in records),
                   verifiedOriginalWindows=len(records), missingOriginalMaps=missing, records=records)
    (arguments.output / "original_map_windows.json").write_text(json.dumps(summary, indent=2) + "\n")
    write_figure(arguments.output / "real_map_cdt.svg", records, False)
    write_figure(arguments.output / "real_map_funnel.svg", records, True)
    print(f"{len(records)} original map windows verified, {summary['verifiedAvailableZones']} source zones, "
          f"{len(missing)} original maps unavailable")


if __name__ == "__main__":
    main()
