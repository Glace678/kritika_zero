# 【模块职责】提供百万级 1->70 级全职业蒙特卡洛仿真的 CLI 入口、多核分片调度与基线误差门禁。
# 【上游入口与下游输出】读取 l112_career_config.json 与仓库只读数据源；输出结构化 JSON 报告与退出码。
# 【线程模型与不变量】固定逻辑分片数按 shard_id 顺序合并，确保同种子跨不同 --workers 输出严格一致。
# 【安全修改指南】仅写 tools/balance_simulator/l112_* 文件；变动门禁逻辑后复跑 test_l112_career_sim.py。

#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import multiprocessing as mp
from pathlib import Path
import sys
import time
from typing import Any

SIM_DIR = Path(__file__).resolve().parent
if str(SIM_DIR) not in sys.path:
    sys.path.insert(0, str(SIM_DIR))

from l112_career_sources import (  # noqa: E402
    MILESTONES,
    SimulationScenario,
    compute_reference_cap_days,
    load_scenario,
)
from l112_career_stats import ShardAggregate  # noqa: E402
from l112_career_worker import (  # noqa: E402
    ShardTask,
    current_rss_mb,
    execute_shard,
    prepare_bands_for_class,
)
from l112_splitmix64 import derive_shard_seed  # noqa: E402


def split_even_counts(total: int, parts: int) -> list[int]:
    """Split an even total career count into non-negative even chunks summing to total."""
    if total < 2 or total % 2 != 0:
        raise ValueError(f"careers must be an even integer >= 2, got {total}")
    total_pairs = total // 2
    effective = min(max(1, parts), total_pairs)
    base_pairs, extra = divmod(total_pairs, effective)
    return [2 * (base_pairs + (1 if idx < extra else 0)) for idx in range(effective)]


def resolve_classes(spec: str, scenario: SimulationScenario) -> list[str]:
    cleaned = spec.strip()
    if cleaned.lower() == "all":
        return list(scenario.class_order)
    requested = [item.strip() for item in cleaned.split(",") if item.strip()]
    if not requested:
        raise ValueError("Empty --classes specification")
    for name in requested:
        if name not in scenario.classes:
            raise ValueError(f"Unknown class '{name}'; expected one of {scenario.class_order}")
    return requested


def build_class_tasks(
    scenario: SimulationScenario,
    class_name: str,
    class_index: int,
    careers: int,
    seed: int,
    logical_shards: int,
    base_max: int,
    vip_bonus: int,
    band_costs: list[int],
    max_days: int,
    power_thresholds: list[float] | None = None,
) -> list[ShardTask]:
    prepared = prepare_bands_for_class(scenario, class_name, band_costs, power_thresholds)
    counts = split_even_counts(careers, logical_shards)
    hist_cfg = scenario.config["histograms"]
    tasks: list[ShardTask] = []
    for shard_id, shard_careers in enumerate(counts):
        shard_seed = derive_shard_seed(seed, shard_id, class_index)
        tasks.append(
            ShardTask(
                shard_id=shard_id,
                class_name=class_name,
                careers=shard_careers,
                seed=shard_seed,
                base_max=base_max,
                vip_bonus=vip_bonus,
                max_days=max_days,
                prepared_bands=prepared,
                hist_cfg=hist_cfg,
            )
        )
    return tasks


def execute_tasks(tasks: list[ShardTask], workers: int) -> list[ShardAggregate]:
    if workers <= 1 or len(tasks) <= 1:
        return [execute_shard(task) for task in tasks]
    pool_size = min(workers, len(tasks))
    with mp.Pool(processes=pool_size) as pool:
        return pool.map(execute_shard, tasks)


def merge_by_class(
    aggregates: list[ShardAggregate], class_names: list[str]
) -> dict[str, ShardAggregate]:
    grouped: dict[str, list[ShardAggregate]] = {name: [] for name in class_names}
    for agg in aggregates:
        grouped[agg.class_name].append(agg)
    merged: dict[str, ShardAggregate] = {}
    for name in class_names:
        shards = sorted(grouped[name], key=lambda item: item.shard_id)
        acc = shards[0]
        for nxt in shards[1:]:
            acc.merge(nxt)
        merged[name] = acc
    return merged


def _rel_error(actual: float, reference: float) -> float:
    if reference == 0.0:
        return 0.0 if actual == 0.0 else 1.0
    return abs(actual - reference) / abs(reference)


def build_parity_check(
    agg: ShardAggregate,
    scenario: SimulationScenario,
    reference_cap_days: int,
    tolerance: float,
) -> dict[str, Any]:
    ref = scenario.benchmark
    inflow_err = _rel_error(agg.inflow_stats.mean, ref.mean_inflow)
    sink_err = _rel_error(agg.sink_stats.mean, ref.mean_sink)
    cap_dist = agg.cap_days_distribution()
    cap_p50_err = _rel_error(float(cap_dist["p50"]), float(reference_cap_days))
    cap_p95_err = _rel_error(float(cap_dist["p95"]), float(reference_cap_days))
    passed = (
        inflow_err <= tolerance
        and sink_err <= tolerance
        and cap_p50_err <= tolerance
        and cap_p95_err <= tolerance
        and agg.insolvencies == 0
        and agg.fatigue_deadlocks == 0
    )
    return {
        "tolerance": tolerance,
        "passed": passed,
        "referenceMeanInflow": ref.mean_inflow,
        "actualMeanInflow": agg.inflow_stats.mean,
        "meanInflowRelativeError": inflow_err,
        "referenceMeanSink": ref.mean_sink,
        "actualMeanSink": agg.sink_stats.mean,
        "meanSinkRelativeError": sink_err,
        "referenceCapDays": reference_cap_days,
        "actualCapDaysP50": cap_dist["p50"],
        "actualCapDaysP95": cap_dist["p95"],
        "capDaysP50RelativeError": cap_p50_err,
        "capDaysP95RelativeError": cap_p95_err,
    }


def format_class_report(
    agg: ShardAggregate,
    scenario: SimulationScenario,
    reference_cap_days: int,
    tolerance: float,
) -> dict[str, Any]:
    total = max(1, agg.careers)
    mean_in = agg.inflow_stats.mean
    mean_out = agg.sink_stats.mean
    return {
        "className": agg.class_name,
        "careers": agg.careers,
        "completed": agg.completed,
        "completionRate": agg.completed / total,
        "insolvencies": agg.insolvencies,
        "bankruptcyRate": agg.insolvencies / total,
        "fatigueDeadlocks": agg.fatigue_deadlocks,
        "fatigueDeadlockRate": agg.fatigue_deadlocks / total,
        "levelStalls": agg.level_stalls,
        "combatPowerStalls": agg.combat_power_stalls,
        "meanInflow": mean_in,
        "meanSink": mean_out,
        "netShare": (mean_in - mean_out) / mean_in if mean_in > 0 else 0.0,
        "meanNetBalance": agg.net_balance_stats.mean,
        "meanRemainingStones": agg.stones_stats.mean,
        "inflowQuantiles": agg.inflow_hist.quantiles_dict(),
        "sinkQuantiles": agg.sink_hist.quantiles_dict(),
        "netBalanceQuantiles": agg.net_balance_hist.quantiles_dict(),
        "capDays": agg.cap_days_distribution(),
        "dailyLevelCurve": agg.daily_level_curve(),
        "bands": agg.band_reports(MILESTONES),
        "parity": build_parity_check(agg, scenario, reference_cap_days, tolerance),
    }


def _resolve_run_params(
    scenario: SimulationScenario,
    profile: str,
    careers: int | None,
    seed: int | None,
    workers: int | None,
    fatigue_base_max: int | None,
    vip_bonus: int | None,
    band_costs: list[int] | None,
    parity_tolerance: float | None,
) -> dict[str, Any]:
    cfg = scenario.config
    prof_cfg = cfg["profiles"][profile]
    fat_cfg = cfg["fatigue"]
    return {
        "total_careers": int(careers if careers is not None else prof_cfg["careers"]),
        "seed": int(seed if seed is not None else cfg["defaults"]["seed"]),
        "workers": int(workers if workers is not None else prof_cfg["workers"]),
        "logical_shards": int(prof_cfg["logicalShards"]),
        "base_max": int(fatigue_base_max if fatigue_base_max is not None else fat_cfg["baseMax"]),
        "vip_bonus": int(vip_bonus if vip_bonus is not None else fat_cfg["vipBonus"]),
        "band_costs": list(band_costs if band_costs is not None else fat_cfg["bandStageCosts"]),
        "max_days": int(fat_cfg["maxDays"]),
        "tolerance": float(
            parity_tolerance if parity_tolerance is not None else cfg["defaults"]["parityTolerance"]
        ),
    }


def _build_global_summary(global_agg: ShardAggregate) -> dict[str, Any]:
    mean_in = global_agg.inflow_stats.mean
    mean_out = global_agg.sink_stats.mean
    return {
        "completed": global_agg.completed,
        "insolvencies": global_agg.insolvencies,
        "fatigueDeadlocks": global_agg.fatigue_deadlocks,
        "levelStalls": global_agg.level_stalls,
        "combatPowerStalls": global_agg.combat_power_stalls,
        "meanInflow": mean_in,
        "meanSink": mean_out,
        "netShare": (mean_in - mean_out) / mean_in if mean_in > 0 else 0.0,
        "meanRemainingStones": global_agg.stones_stats.mean,
        "capDays": global_agg.cap_days_distribution(),
        "dailyLevelCurve": global_agg.daily_level_curve(),
        "bands": global_agg.band_reports(MILESTONES),
    }


def _assemble_report(
    scenario: SimulationScenario,
    profile: str,
    params: dict[str, Any],
    selected: list[str],
    shard_results: list[ShardAggregate],
    merged: dict[str, ShardAggregate],
    elapsed_sec: float,
) -> dict[str, Any]:
    ref_days = compute_reference_cap_days(
        scenario.band_clears, params["base_max"], params["vip_bonus"], params["band_costs"]
    )
    tol = params["tolerance"]
    class_reports = {
        name: format_class_report(merged[name], scenario, ref_days, tol) for name in selected
    }
    global_agg = _merge_all_classes(merged, selected)
    global_parity = build_parity_check(global_agg, scenario, ref_days, tol)
    all_passed = global_parity["passed"] and all(
        rep["parity"]["passed"] for rep in class_reports.values()
    )
    main_rss = current_rss_mb()
    worker_rss = max((item.worker_rss_mb for item in shard_results), default=main_rss)
    return {
        "schema": 1,
        "simulator": scenario.config["simulatorId"],
        "profile": profile,
        "seed": params["seed"],
        "workers": params["workers"],
        "logicalShards": params["logical_shards"],
        "totalCareers": global_agg.careers,
        "classesCount": len(selected),
        "elapsedSeconds": elapsed_sec,
        "peakRssMb": max(main_rss, worker_rss),
        "mainProcessRssMb": main_rss,
        "maxWorkerRssMb": worker_rss,
        "fatigueConfig": {
            "baseMax": params["base_max"],
            "vipBonus": params["vip_bonus"],
            "bandStageCosts": params["band_costs"],
            "referenceCapDays": ref_days,
        },
        "summary": _build_global_summary(global_agg),
        "parity": global_parity,
        "allParityPassed": all_passed,
        "classes": class_reports,
    }


def run_simulation(
    repo_root: Path,
    profile: str = "ci",
    careers: int | None = None,
    seed: int | None = None,
    workers: int | None = None,
    classes_spec: str | None = None,
    fatigue_base_max: int | None = None,
    vip_bonus: int | None = None,
    band_costs: list[int] | None = None,
    power_thresholds: list[float] | None = None,
    parity_tolerance: float | None = None,
) -> dict[str, Any]:
    """Run full multi-shard career Monte Carlo simulation and return structured JSON dict."""
    t0 = time.perf_counter()
    scenario = load_scenario(repo_root)
    params = _resolve_run_params(
        scenario, profile, careers, seed, workers,
        fatigue_base_max, vip_bonus, band_costs, parity_tolerance,
    )
    selected = resolve_classes(classes_spec or scenario.config["defaults"]["defaultClass"], scenario)
    per_class_counts = split_even_counts(params["total_careers"], len(selected))
    tasks: list[ShardTask] = []
    for idx, cls_name in enumerate(selected):
        cls_idx = scenario.class_order.index(cls_name)
        tasks.extend(
            build_class_tasks(
                scenario, cls_name, cls_idx, per_class_counts[idx], params["seed"],
                params["logical_shards"], params["base_max"], params["vip_bonus"],
                params["band_costs"], params["max_days"], power_thresholds,
            )
        )
    shard_results = execute_tasks(tasks, params["workers"])
    merged = merge_by_class(shard_results, selected)
    return _assemble_report(
        scenario, profile, params, selected, shard_results, merged, time.perf_counter() - t0
    )


def _merge_all_classes(
    merged: dict[str, ShardAggregate], selected: list[str]
) -> ShardAggregate:
    first = merged[selected[0]]
    if len(selected) == 1:
        return first
    import copy

    total = copy.deepcopy(first)
    for name in selected[1:]:
        total.merge(merged[name])
    return total


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="L112 Pure-Python SplitMix64 multi-core career balance simulator."
    )
    parser.add_argument("--profile", choices=("ci", "full"), default="ci")
    parser.add_argument("--careers", type=int, default=None)
    parser.add_argument("--seed", type=int, default=None)
    parser.add_argument("--workers", type=int, default=None)
    parser.add_argument("--classes", type=str, default=None)
    parser.add_argument("--fatigue-base-max", type=int, default=None)
    parser.add_argument("--vip-bonus", type=int, default=None)
    parser.add_argument("--parity-tolerance", type=float, default=None)
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--repo-root", type=Path, default=SIM_DIR.parents[1])
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    report = run_simulation(
        repo_root=args.repo_root.resolve(),
        profile=args.profile,
        careers=args.careers,
        seed=args.seed,
        workers=args.workers,
        classes_spec=args.classes,
        fatigue_base_max=args.fatigue_base_max,
        vip_bonus=args.vip_bonus,
        parity_tolerance=args.parity_tolerance,
    )
    payload = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(payload + "\n", encoding="utf-8")
    else:
        print(payload)
    return 0 if report["allParityPassed"] else 2


if __name__ == "__main__":
    sys.exit(main())
