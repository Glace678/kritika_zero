# 【模块职责】独立复算原生布料在同一主机的五档帧率原始时长和实际胶囊碰撞证据。
# 【上游入口与下游输出】输入配对时长、三份独立几何回执和对应动态库；失败时保留原始数据。
# 【线程模型与不变量】只读，绝不执行证物或调整阈值；只核对同一自有姿态组。
# 【安全修改指南】整个预算每帧严格小于120微秒；通过自有样本也不能冒充原版角色的门禁。
import argparse
from hashlib import file_digest
import json
from pathlib import Path
import statistics

RATES = (30, 60, 120, 144, 240)
ORDER = ("native", "candidate", "candidate", "native", "native", "candidate")
LABELS = ("baseline", "candidate", "scalar")
LIMIT_NS = 120_000


def need(condition, message):
    if not condition:
        raise ValueError(message)


def read(path, maximum):
    need(path.is_file() and 0 < path.stat().st_size <= maximum, "missing or oversized evidence")
    return json.loads(path.read_bytes())


def digest(path):
    with path.open("rb") as fp:
        return file_digest(fp, "sha256").hexdigest()


def integers(values):
    return all(type(value) is int and value > 0 for value in values)


def distribution(values):
    ordered = sorted(values)
    count = len(ordered)
    return {"min": ordered[0], "p50": statistics.median(ordered),
            "p95": ordered[(95 * count + 99) // 100 - 1],
            "p99": ordered[(99 * count + 99) // 100 - 1], "max": ordered[-1],
            "fail": sum(elapsed >= LIMIT_NS for elapsed in ordered)}


def frame_measurement(record, hz):
    frames = record["frames"]
    expected = 2 * hz
    need(len(frames) == len(record["states"]) == expected, "dropped frame")
    solve, whole = [], []
    tick = 0
    for index, row in enumerate(frames, 1):
        need(len(row) == 6 and integers(row) and row[0] == index, "missing raw interval")
        tick += row[1]
        need(1 <= row[1] <= 8 and tick == (index * 240) // hz, "clock phase or catch-up changed")
        need(row[5] >= sum(row[2:5]), "whole timeframe did not fully enclose the observed cost")
        solve.append(row[3])
        whole.append(row[5])
    return {"frames": expected, "solve_ns": distribution(solve), "whole_ns": distribution(whole)}


def measures(timing_file):
    results = read(timing_file, 3 * 1024 * 1024)
    need(tuple(row["name"] for row in results) == ORDER, "expected three alternating pairs")
    need(integers([row["pid"] for row in results]), "missing process identifier")
    need(len({row["pid"] for row in results}) == 6, "same-process repeats")
    need(len({row["core"] for row in results}) == 1, "not one isolated computation core")
    expected = results[0]["samples"]
    summary = []
    for row in results:
        need(set(map(str, RATES)) == row["samples"].keys(), "rate miscoverage")
        by_rate = {}
        for hz in RATES:
            key = str(hz)
            same = expected[key]
            result = row["samples"][key]
            need(all(same[field] == result[field] for field in ("states", "totals", "trajectory")),
                 "baseline trajectory diverges")
            by_rate[key] = frame_measurement(result, hz)
        summary.append({"stage": row["name"], "pid": row["pid"], "core": row["core"], "rates": by_rate})
    return summary


def geometry(folder, builds):
    rows = []
    for kind in LABELS:
        row = read(folder / (kind + ".json"), 3 * 1024 * 1024)
        need(row["kind"] == kind and row["binary"] == digest(builds / kind / "libkritika_physics_next.so"),
             "geometry receipt from different native library")
        check_geometry(row)
        rows.append(row)
    need(len({row["pid"] for row in rows}) == 3, "geometry processes not independent")
    need(all(all(row[key] == rows[0][key] for key in ("geometry", "controls", "room")) for row in rows),
         "baseline or scalar differs from narrowed candidate")
    return {"trace": rows[0]["geometry"]["route_digest"], "capsule_count": 14,
            "queries": rows[0]["geometry"]["validation"]["queries"],
            "room_ticks": rows[0]["room"]["room_ticks"], "exact_geometry": True}


def check_geometry(row):
    path = row["geometry"]
    reach = path["validation"]
    need(path["microsteps"] == 480 and reach["queries"] == 481 * 168 * 14, "not all owned capsule spans")
    need(reach["undecided"] == reach["intersections"] == 0, "violated whole-span collision")
    need(0 <= path["cadence"]["hanging_relative"] < .015, "inconsistent relative hanging sag")
    need(row["room"]["room_ticks"] == 240 and row["room"]["microsteps"] == 480, "missing coupled room")
    need(row["controls"]["crossing_seeds"] == row["controls"]["near_clear"] == 10_000,
         "incomplete independent overlap control")


def report(timing, geometry_root, libraries):
    clocks = measures(timing)
    shapes = geometry(geometry_root, libraries)
    rows = [row["rates"] for row in clocks if row["stage"] == "candidate"]
    failed = {str(hz): {mode: sum(run[str(hz)][mode]["fail"] for run in rows)
                       for mode in ("solve_ns", "whole_ns")} for hz in RATES}
    valid = not any(any(rate.values()) for rate in failed.values())
    compared = 0
    for process in clocks:
        compared += sum(x["frames"] for x in process["rates"].values())
    return {"scope": "owned mechanical lab only; no original client/win11", "formal_acceptance": False,
            "source_raw_sha256": digest(timing), "geometry": shapes, "budget_ns": LIMIT_NS,
            "independent": clocks, "misses": failed, "same_bits_at_presentation": compared,
            "all_measured_samples_under_budget": valid}


def main():
    parser = argparse.ArgumentParser(description="Independent owned H94 native fabric measurement")
    for label in ("timing", "geometry", "libraries"):
        parser.add_argument(label, type=lambda item: Path(item).resolve(strict=True))
    args = parser.parse_args()
    summary = report(args.timing, args.geometry, args.libraries)
    print(json.dumps(summary, sort_keys=True, indent=2))
    return 0 if summary["all_measured_samples_under_budget"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
