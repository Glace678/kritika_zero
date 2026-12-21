#!/usr/bin/env python3
# 【模块职责】将已有 Java/C++ 几何 CSV 汇总成匹配的基准表，不重新运行计时。
# 【上游入口与下游输出】仍由原路径的五行转发器调用，命令行位置参数、输出及所有公开函数均保留。
# 【线程模型与不变量】本工具只处理显式提供的历史数值；不得把合成输入或旧数字当作本期性能实测。
# 【安全修改指南】改图时保留原始 CSV 与单位；检查输入对应同一运行而不是只看图标题。
"""Package SAH-BVH benchmark CSV rows and render the recorded scaling curves."""

import argparse
import csv
import json
from pathlib import Path
import platform

NAMES = ("n", "samples", "hits", "build_ms", "mean_nodes", "mean_leaf_primitives",
         "tree_p99_us", "linear_p99_us", "p99_speedup")
SIZES = (100, 1000, 10000, 50000)


def read_rows(path):
    fields = {}
    with path.open() as source:
        reader = csv.DictReader(source, fieldnames=NAMES)
        for row in reader:
            record = {field: float(value) for field, value in row.items()}
            for field in ("n", "samples", "hits"):
                record[field] = int(record[field])
            record["mean_linear_primitives"] = record["n"]
            fields[record["n"]] = record
    if tuple(fields) != SIZES:
        raise ValueError(f"{path} has invalid scene sizes")
    return list(fields.values())


def collect(directory):
    runs = {}
    for workload in ("local", "long"):
        runs[workload] = {}
        for language in ("java", "cpp"):
            runs[workload][language] = {}
            for clock in ("wall", "cpu"):
                path = directory / f"bvh-{language}-{workload}-{clock}.csv"
                runs[workload][language][clock] = read_rows(path)
    verify_match(runs)
    cpu_model = platform.processor()
    cpuinfo = Path("/proc/cpuinfo")
    if cpuinfo.is_file():
        for line in cpuinfo.read_text().splitlines():
            if line.startswith("model name"):
                cpu_model = line.partition(":")[2].strip()
                break
    return {
        "cpu": cpu_model,
        "platform": platform.platform(),
        "java_benchmark_vm": "-XX:ActiveProcessorCount=2 -Xbatch -XX:-TieredCompilation -XX:CompileThreshold=500",
        "cpp_benchmark_flags": "-std=c++20 -O2 -ffp-contract=off",
        "runs": runs,
    }


def verify_match(runs):
    for languages in runs.values():
        reference = languages["java"]["wall"]
        for timers in languages.values():
            for samples in timers.values():
                verify_samples(samples, reference)


def verify_samples(samples, reference):
    for row, expected in zip(samples, reference, strict=True):
        for field in ("n", "samples", "hits", "mean_nodes", "mean_leaf_primitives"):
            if row[field] != expected[field]:
                raise ValueError(f"BVH topology/query parity: {field}: {row} / {expected}")


def render(directory, report):
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as pyplot

    figure, axes = pyplot.subplots(2, 2, figsize=(12, 8))
    for row, workload in enumerate(("local", "long")):
        for column, clock in enumerate(("wall", "cpu")):
            axis = axes[row][column]
            for language in ("java", "cpp"):
                samples = report["runs"][workload][language][clock]
                axis.plot(SIZES, [entry["p99_speedup"] for entry in samples],
                          marker="o", label=language)
            axis.axhline(30, linestyle="--", color="gray", label="30× target")
            axis.set(xscale="log", yscale="log", title=f"{workload} · {clock}",
                     xlabel="Static AABBs", ylabel="P99 speedup vs linear")
            axis.set_xticks(SIZES, ("100", "1k", "10k", "50k"))
            axis.grid(True, which="both", alpha=.2)
            axis.legend()
    figure.suptitle("Phase 10 · SAH-BVH scaling · shared Linux host")
    save_figure(directory, figure, "bvh_p99_scaling")
    pyplot.close(figure)

    figure, axis = pyplot.subplots(figsize=(9, 5))
    for workload in ("local", "long"):
        samples = report["runs"][workload]["java"]["wall"]
        axis.plot(SIZES, [entry["mean_nodes"] for entry in samples], marker="o", label=f"{workload}: tree nodes")
        axis.plot(SIZES, [entry["mean_leaf_primitives"] for entry in samples],
                  marker="s", label=f"{workload}: tree primitives")
    axis.plot(SIZES, SIZES, color="black", label="linear primitives")
    axis.set(xscale="log", yscale="log", title="Structural query work (clock-independent)",
             xlabel="Static AABBs", ylabel="Mean slab tests per query")
    axis.set_xticks(SIZES, ("100", "1k", "10k", "50k"))
    axis.grid(True, which="both", alpha=.2)
    axis.legend()
    save_figure(directory, figure, "bvh_node_scaling")
    pyplot.close(figure)


def save_figure(directory, figure, name):
    figure.tight_layout()
    figure.savefig(directory / f"{name}.svg")
    figure.savefig(directory / f"{name}.png", dpi=220)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("result_directory", type=Path)
    parser.add_argument("--no-plots", action="store_true")
    args = parser.parse_args()
    result = collect(args.result_directory)
    (args.result_directory / "bvh_benchmark.json").write_text(json.dumps(result, indent=2) + "\n")
    if not args.no_plots:
        render(args.result_directory, result)


if __name__ == "__main__":
    main()
