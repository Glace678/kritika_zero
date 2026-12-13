"""Validate each available immutable FE126 map's full rectangular terrain-water grid."""

import argparse
from hashlib import sha256
import json
from pathlib import Path
import subprocess
import sys

from p10_navigation_maps import available_originals, conservative_grid, raw_depths


def main():
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--sources", required=True, type=Path)
    options.add_argument("--zones", required=True, type=Path)
    options.add_argument("--client-tools", required=True, type=Path)
    options.add_argument("--classes", required=True, type=Path)
    options.add_argument("--scratch", required=True, type=Path)
    options.add_argument("--result", required=True, type=Path)
    options.add_argument("--require-all-originals", action="store_true")
    options.add_argument("--java", default="java")
    run(options.parse_args())


def run(args):
    sys.path.insert(0, str(args.client_tools))
    from p9_map_water_unlocker import Map

    args.scratch.mkdir(parents=True, exist_ok=True)
    data = json.loads(args.zones.read_bytes())
    sources = available_originals(data["index"], args.sources)
    missing = [Path(entry["path"]).stem for entry in data["index"] if Path(entry["path"]).stem not in sources]
    if not sources:
        raise ValueError("No original FE126 maps matched indexed SHA-256")
    if missing and args.require_all_originals:
        raise ValueError(f"{len(missing)} indexed original files are unavailable")
    results = [verify(name, source, Map(source.read_bytes()), args) for name, source in sorted(sources.items())]
    combined = dict(missingOriginals=sorted(missing), verifiedMaps=len(results),
                    verifiedTerrainCells=sum(result["cells"] for result in results),
                    terrainTriangles=sum(result["triangles"] for result in results),
                    results=results,
                    limitation="Terrain/water only; no stage-physics, authored obstacles or object colliders.")
    args.result.write_text(json.dumps(combined, indent=2) + "\n", encoding="utf-8")


def verify(name, source, native_map, args):
    width, height, dx, dz, _ = native_map.terrain()
    depths = conservative_grid(raw_depths(native_map, dx, dz))
    fixture = args.scratch / f"{name}.txt"
    with fixture.open("w", encoding="ascii", newline="\n") as stream:
        stream.write(f"{name} {width - 1} {height - 1} {dx} {dz}\n")
        for z in range(height - 1):
            line = " ".join(str(depths.get((x, z), 0.0)) for x in range(width - 1))
            stream.write(line + "\n")
    command = [args.java, "-Xmx384m", "-cp", str(args.classes),
               "Phase10NavigationWholeTerrainRegression", str(fixture)]
    result = subprocess.run(command, check=True, capture_output=True, text=True)
    report = json.loads(result.stdout)
    report["sourceSha256"] = sha256(source.read_bytes()).hexdigest()
    return report


if __name__ == "__main__":
    main()
