#!/usr/bin/env python3
"""Compare independent repeats of the exact same sweep workload.

Measure time in microseconds and speedup as linear P99 / tree P99 within each run.
Do not take a best run or silently average unlike timing modes. A median summarizes
typical performance; the slowest result remains visible and independently gated.
"""

import argparse
import hashlib
from itertools import product
import json
import math
from pathlib import Path
from statistics import median

from p10_geometry_bench_report import SIZES, verify_match


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reports", required=True, nargs="+", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    if len(args.reports) < 3:
        parser.error("At least three runs required")
    return args


def load_runs(paths):
    hashes = []
    reports = []
    environment = None
    for path in paths:
        raw = path.read_bytes()
        fingerprint = hashlib.sha256(raw).hexdigest()
        if fingerprint in hashes:
            raise ValueError("Duplicate timing report")
        report = json.loads(raw)
        verify_match(report["runs"])
        context = {key: value for key, value in report.items() if key != "runs"}
        if environment is None:
            environment = context
        if context != environment:
            raise ValueError("Unmatched benchmark environments")
        reports.append(report["runs"])
        hashes.append(fingerprint)
    return reports, hashes, environment


def check_repeats(samples):
    first = samples[0]
    for result in samples:
        for key in ("n", "samples", "hits", "mean_nodes", "mean_leaf_primitives"):
            if result[key] != first[key]:
                raise ValueError("Query work differs across repeats")
        tree = result["tree_p99_us"]
        linear = result["linear_p99_us"]
        if not (math.isfinite(tree) and math.isfinite(linear) and min(tree, linear) > 0):
            raise ValueError("Missing or invalid timing")
        if not math.isclose(linear / tree, result["p99_speedup"], rel_tol=0, abs_tol=1e-6):
            raise ValueError("Rounded ratio inconsistent with raw clocks")


def summarize(runs, location):
    language, workload, clock, index = location
    samples = [run[workload][language][clock][index] for run in runs]
    check_repeats(samples)
    ratios = [row["linear_p99_us"] / row["tree_p99_us"] for row in samples]
    if samples[0]["n"] != SIZES[index]:
        raise ValueError("Unexpected scene size")
    return {
        "n": SIZES[index],
        "language": language,
        "workload": workload,
        "clock": clock,
        "measured_per_repeat": samples[0]["samples"],
        "median_tree_us": median(row["tree_p99_us"] for row in samples),
        "median_linear_us": median(row["linear_p99_us"] for row in samples),
        "ratios": ratios,
        "median_ratio": median(ratios),
        "min_ratio": min(ratios),
        "max_ratio": max(ratios),
        "runs_at_least_30": sum(value >= 30 for value in ratios),
    }


def render(output, rows):
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as pyplot

    figure, axes = pyplot.subplots(2, 2, figsize=(13, 8.5), layout="constrained")
    for panel, (clock, workload) in zip(
        axes.flat, product(("wall", "cpu"), ("local", "long")), strict=True
    ):
        selected = [row for row in rows if row["clock"] == clock and row["workload"] == workload]
        for language, color in (("java", "#006c6b"), ("cpp", "#925013")):
            series = [row for row in selected if row["language"] == language]
            low = [row["min_ratio"] for row in series]
            high = [row["max_ratio"] for row in series]
            center = [row["median_ratio"] for row in series]
            legend = "Java" if language == "java" else "C++"
            panel.fill_between(SIZES, low, high, color=color, alpha=0.11)
            panel.plot(SIZES, center, "o-", color=color, label=legend)
        panel.axhline(30, color="#465369", linestyle="--", linewidth=1, label="30x")
        panel.axvline(10_000, color="#465369", linestyle=":", linewidth=1)
        panel.set(xscale="log", yscale="log", xlabel="Static AABB count", ylabel="P99 speedup (x)")
        panel.set_xticks(SIZES, ("100", "1k", "10k", "50k"))
        panel.set_title(f"{workload.capitalize()} sweeps / {clock} clock", loc="left")
        panel.grid(axis="y", alpha=0.2)
        panel.legend(loc="upper left")
    figure.suptitle("SAH-BVH matched repeats   |   median paired speedup and full min-max band")
    figure.savefig(output / "bvh_repeated.png", dpi=220)
    pyplot.close(figure)


def main():
    args = arguments()
    runs, hashes, environment = load_runs(args.reports)
    combinations = product(("java", "cpp"), ("local", "long"), ("wall", "cpu"), range(len(SIZES)))
    rows = [summarize(runs, key) for key in combinations]
    target = [row for row in rows if row["n"] == 10_000]
    result = {
        "environment": environment,
        "input_sha256": hashes,
        "statistic": "paired linear P99 / tree P99; median across reports, never pooled percentiles",
        "n10000_all_medians_reach_30": all(row["median_ratio"] >= 30 for row in target),
        "n10000_all_repeats_reach_30": all(row["min_ratio"] >= 30 for row in target),
        "rows": rows,
    }
    args.output.mkdir(parents=True)
    target_file = args.output / "bvh_repeated.json"
    target_file.write_text(json.dumps(result, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    render(args.output, rows)
    print("N=10000, all medians >=30:", result["n10000_all_medians_reach_30"])
    print("N=10000, all repeats >=30:", result["n10000_all_repeats_reach_30"])


if __name__ == "__main__":
    main()
