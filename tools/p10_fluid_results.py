#!/usr/bin/env python3
"""Verify an independent Decimal dry-bed Riemann oracle and aggregate measured output."""

import argparse
import csv
from decimal import Decimal, localcontext
import hashlib
import json
import os
from pathlib import Path
import platform
from statistics import median


G = Decimal("9.81")


def exact_dam_average(left, right, time, celerity):
    """Cell average of the shallow-water dry dam-break fan, integrated in similarity coordinates."""
    xi_left = left / time
    xi_right = right / time
    wet_edge = -celerity
    front = 2 * celerity
    flooded_width = max(Decimal(0), min(xi_right, wet_edge) - xi_left)
    fan_start = max(wet_edge, xi_left)
    fan_end = min(front, xi_right)
    depth = flooded_width
    discharge = Decimal(0)
    if fan_end > fan_start:
        r_left = front - fan_start
        r_right = front - fan_end
        cube_difference = r_left ** 3 - r_right ** 3
        fourth_difference = r_left ** 4 - r_right ** 4
        depth += cube_difference / (27 * G)
        discharge = 2 * (celerity * cube_difference - fourth_difference / 4) / (27 * G)
    return depth * time / (right - left), discharge * time / (right - left)


def dam_break_oracle(file):
    with localcontext() as context:
        context.prec = 64
        celerity = G.sqrt()
        all_levels = {}
        with file.open(encoding="ascii") as stream:
            for row in csv.DictReader(stream):
                count = int(row["count"])
                index, depth_error, discharge_error = all_levels.get(count, (0, Decimal(0), Decimal(0)))
                dx = Decimal(6) / count
                left = -3 + index * dx
                right = left + dx
                height, flow = exact_dam_average(left, right, Decimal(row["time_s"]), celerity)
                depth_error += abs(Decimal(row["h_m"]) - height) * dx
                discharge_error += abs(Decimal(row["q_m2ps"]) - flow) * dx
                all_levels[count] = (index + 1, depth_error, discharge_error)
        levels = {}
        for count, (index, depth_error, discharge_error) in sorted(all_levels.items()):
            if index != count:
                raise ValueError("Incomplete dam-break simulation")
            levels[count] = {
                "depth_l1_m2": float(depth_error),
                "discharge_l1_m3_per_s": float(discharge_error),
            }
    if set(levels) != {160, 320}:
        raise ValueError("Expected the two specified dam-break resolutions")
    return check_dam_convergence(levels)


def check_dam_convergence(levels):
    limits = {"depth_l1_m2": 0.04, "discharge_l1_m3_per_s": 0.08}
    ratios = {}
    for measure, tolerance in limits.items():
        fine = levels[320][measure]
        ratios[measure] = fine / levels[160][measure]
        if not (ratios[measure] < 0.85 and fine < tolerance):
            raise AssertionError(f"Dam-break analytic comparison failed: {measure} {levels}")
    return {"oracle_decimal_digits": 64, "levels": levels, "fine_to_coarse_ratios": ratios}


def read_json_lines(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def nav_report(work, nav_path):
    if not nav_path:
        return None
    summary = {"sha256": sha256(nav_path), "bytes": nav_path.stat().st_size}
    summary["observations"] = read_json_lines(work / "nav.jsonl")
    total = summary["observations"][-1]
    summary["target_23_maps_18606_zones"] = total["maps"] == 23 and total["zones"] == 18606
    return summary


def bench_report(work):
    items = read_json_lines(work / "benchmark.jsonl")
    substep = [item for item in items if item["case"] == "64x64_forced_java"]
    frame = [item for item in items if item["case"] == "64x64_forced_java_60hz_frame"]
    if not substep or not frame:
        raise ValueError("Expected both one-substep and full-frame measurements")
    total_samples = sum(item["samples"] for item in substep)
    pooled_mean = sum(item["mean_us"] * item["samples"] for item in substep) / total_samples
    return {
        "unit": "microseconds (wall clock, timed kernel only; forcing occurs between timestamps)",
        "signal_selection": "symmetric local HLL",
        "forks": substep,
        "total_substep_measurements": total_samples,
        "pooled_mean_us": pooled_mean,
        "target_350_us_pooled_mean": pooled_mean < 350.0,
        "median_of_fork_p50_us": median(item["p50_us"] for item in substep),
        "median_of_fork_mean_us": median(item["mean_us"] for item in substep),
        "target_350_us_all_fork_means": all(item["mean_us"] < 350.0 for item in substep),
        "target_350_us_all_fork_p99": all(item["p99_us"] < 350.0 for item in substep),
        "full_60hz_frame_followup": frame,
    }


def host_report(work):
    report = {"platform": platform.platform(), "pin_cpu": os.environ.get("FLUID_PIN_CPU")}
    report["java"] = (work / "java.version").read_text().splitlines()
    report["cxx"] = (work / "cpp.version").read_text().splitlines()[0]
    model = Path("/proc/cpuinfo")
    if model.exists():
        lines = model.read_text().splitlines()
        names = {line.split(":", 1)[1].strip() for line in lines if line.startswith("model name") and ":" in line}
        report["cpu_models"] = sorted(names)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--nav", type=Path)
    args = parser.parse_args()
    parity_file = args.work / "java.bin"
    report = {
        "host": host_report(args.work),
        "synthetic": read_json_lines(args.work / "regression.jsonl"),
        "dam_break_decimal": dam_break_oracle(args.work / "csv" / "dam_break.csv"),
        "parity": {
            "binary64_values": parity_file.stat().st_size // 8,
            "fixtures": 12,
            "substeps_per_fixture": 480,
            "snapshots_per_fixture": 25,
            "byte_identical": parity_file.read_bytes() == (args.work / "cpp.bin").read_bytes(),
            "sha256": sha256(parity_file),
        },
        "production_adapter": read_json_lines(args.work / "live.jsonl"),
        "real_nav": nav_report(args.work, args.nav),
        "benchmark": bench_report(args.work),
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    print(args.output)


if __name__ == "__main__":
    main()
