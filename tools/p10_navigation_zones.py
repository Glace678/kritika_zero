"""Run the production v2 water-zone loader and terrain navigation API for every supplied map."""

import argparse
from collections import defaultdict
from fractions import Fraction
from hashlib import sha256
import json
from pathlib import Path
import subprocess


def main():
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--zones", required=True, type=Path)
    options.add_argument("--classes", required=True, type=Path)
    options.add_argument("--scratch", required=True, type=Path)
    options.add_argument("--result", required=True, type=Path)
    options.add_argument("--java", default="java")
    options.add_argument("--require-all-indexed-maps", action="store_true")
    options.add_argument("--expected-maps", type=int)
    options.add_argument("--expected-zones", type=int)
    options.add_argument("--source-audit", type=Path)
    args = options.parse_args()
    run(args)


def run(args):
    args.scratch.mkdir(parents=True, exist_ok=True)
    blob = args.zones.read_bytes()
    parsed = json.loads(blob)
    by_map = defaultdict(list)
    for zone in parsed["zones"]:
        by_map[zone["map"]].append(zone)
    indexed = {Path(entry["path"]).stem for entry in parsed.get("index", [])}
    missing = sorted(indexed - by_map.keys())
    if args.require_all_indexed_maps and missing:
        raise ValueError(f"No supplied zones for indexed maps: {', '.join(missing)}")
    if not by_map:
        raise ValueError("No supplied water zones")
    expected_counts(args, parsed, by_map)
    audit_digest = verify_source_audit(args.source_audit, parsed, by_map)
    results = []
    fingerprints = defaultdict(list)
    for index, (map_id, zones) in enumerate(sorted(by_map.items())):
        result = verify_map(args, index, map_id, zones)
        fingerprint = zone_fingerprint(zones)
        result["zoneGeometryFingerprint"] = fingerprint
        fingerprints[fingerprint].append(map_id)
        results.append(result)
    matches = [names for names in fingerprints.values() if len(names) > 1]
    summary = dict(datasetSha256=sha256(blob).hexdigest(), maps=len(results), zones=len(parsed["zones"]),
                   missingIndexedMaps=missing, distinctZoneGeometry=len(fingerprints),
                   matchingGeometryGroups=matches, sourceAuditSha256=audit_digest, results=results)
    args.result.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")


def expected_counts(args, parsed, by_map):
    if args.expected_maps is not None and len(by_map) != args.expected_maps:
        raise ValueError(f"Expected {args.expected_maps} maps, received {len(by_map)}")
    if args.expected_zones is not None and len(parsed["zones"]) != args.expected_zones:
        raise ValueError(f"Expected {args.expected_zones} zones, received {len(parsed['zones'])}")
    if args.require_all_indexed_maps and not parsed.get("index"):
        raise ValueError("An explicit nonempty map index is required")
    if parsed.get("decodedMaps", len(by_map)) != len(by_map):
        raise ValueError("Declared decoded map count differs from actual zones")


def verify_source_audit(path, parsed, by_map):
    if path is None:
        return None
    blob = path.read_bytes()
    audit = json.loads(blob)
    if audit["total_maps"] != len(by_map) or audit["total_zones"] != len(parsed["zones"]):
        raise ValueError("The companion audit's totals differ from the supplied resource")
    metadata = {item["map"]: item for item in audit["maps"]}
    indexed = {Path(item["path"]).stem: item for item in parsed["index"]}
    if metadata.keys() != by_map.keys() or indexed.keys() != by_map.keys():
        raise ValueError("The companion audit, index, and water-zone group IDs differ")
    for name, zones in by_map.items():
        record, index = metadata[name], indexed[name]
        if record["zones"] != len(zones) or record["sha256"] != index["sha256"] or record["path"] != index["path"]:
            raise ValueError(f"Map counts or indexed-original metadata differ from supplied audit: {name}")
    return sha256(blob).hexdigest()


def zone_fingerprint(zones):
    rows = []
    for zone in zones:
        independent = {key: value for key, value in zone.items() if key != "map"}
        rows.append(json.dumps(independent, sort_keys=True, separators=(",", ":")))
    return sha256("\n".join(sorted(rows)).encode("utf-8")).hexdigest()


def verify_map(args, index, map_id, zones):
    scratch = args.scratch / f"map-{index:04}.json"
    # Shard per authored map before passing the original service's 8 MiB loader guard.
    scratch.write_text(json.dumps(dict(version=2, zones=zones), separators=(",", ":")), encoding="utf-8")
    command = [args.java, "-Xmx384m", "-cp", str(args.classes), "Phase10NavigationResourceRegression",
               map_id, str(scratch)]
    result = run_checked(command)
    command[4] = "Phase10NavigationAdaptiveResourceRegression"
    witness = run_checked(command)
    result["adaptiveWitness"] = witness
    result["rationalBilinearChecks"] = verify_rational_witness(zones, witness)
    return result


def verify_rational_witness(zones, witness):
    xmin, zmin, xmax, zmax = witness["sourceTile"]
    matches = [zone for zone in zones if zone["polygon"][0] == [xmin, zmin]
               and zone["polygon"][2] == [xmax, zmax]]
    if len(matches) != 1:
        raise ValueError("Adaptive witness did not uniquely identify an original source tile")
    original = matches[0]
    domain = tuple(map(Fraction, witness["sourceTile"]))
    raw = tuple(map(Fraction, original["depth"]))
    verify_endpoints(original, witness, domain, raw)
    return 2 + verify_subcells(witness, domain, raw)


def verify_endpoints(original, witness, domain, raw):
    for point, bounds in ((witness["route"][0], witness["startDepthBounds"]),
                          (witness["route"][-1], witness["finishDepthBounds"])):
        exact = bilinear(domain, raw, *point)
        lower, upper = map(Fraction, bounds)
        if not 0 < lower <= exact <= upper <= Fraction(original["limit"]):
            raise ValueError("Endpoint depth or directed rounding failed independent rational check")


def verify_subcells(witness, domain, depths):
    width = witness["resolution"]
    axis_x, axis_z = witness["axisX"], witness["axisZ"]
    if len(axis_x) != width + 1 or len(axis_z) != width + 1:
        raise ValueError("Refined grid shape does not match recorded subdivision count")
    count = 0
    for index, bound in enumerate(witness["upperDepthGrid"]):
        row, column = divmod(index, width)
        for point in subcell_corners(axis_x, axis_z, row, column):
            if Fraction(bound) < bilinear(domain, depths, *point):
                raise ValueError("Subcell depth ceiling underestimated exact source bilinear profile")
            count += 1
    return count


def subcell_corners(axis_x, axis_z, row, column):
    return [(axis_x[column], axis_z[row]), (axis_x[column + 1], axis_z[row]),
            (axis_x[column + 1], axis_z[row + 1]), (axis_x[column], axis_z[row + 1])]


def bilinear(domain, depths, x, z):
    xmin, zmin, xmax, zmax = domain
    distance_x = (Fraction(x) - xmin) / (xmax - xmin)
    distance_z = (Fraction(z) - zmin) / (zmax - zmin)
    bottom = depths[0] + (depths[1] - depths[0]) * distance_x
    top = depths[3] + (depths[2] - depths[3]) * distance_x
    return bottom + (top - bottom) * distance_z


def run_checked(command):
    result = subprocess.run(command, check=False, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"{command[-2]}: {result.stderr.strip()}")
    return json.loads(result.stdout)


if __name__ == "__main__":
    main()
