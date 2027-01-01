# 【模块职责】L114 纯标准库掉落与保底统计审计器唯一规范入口，整合卡方/KS/BH-FDR/离线日志与静态不变量审计。
# 【上游入口与下游输出】由 CLI 或单测调用；只读扫描 Java 规则源与可选 JSONL 日志，输出统一 JSON 审计报告。
# 【线程模型与不变量】单进程确定性种子执行，只读访问仓库源码；绝不修改任何原版配置或业务表。
# 【安全修改指南】改动审计入口或裁决逻辑后运行 python3 -m unittest tools/balance_simulator/l114_test_drop_pity_audit.py -v。
"""Unified L114 pure-stdlib drop & pity statistical and static invariant auditor."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import random
import sys
import time
from typing import Any, Dict, List, Optional, Sequence

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from l114_condition_audit import (
    CARD_DRAWS_REL,
    SETTLEMENT_DAO_REL,
    classify_pool_scenario,
    evaluate_fixture_mode,
    matches_drop_condition,
    run_dilution_audit,
    run_static_audit,
    sample_categorical,
)
from l114_pool_models import (
    audit_deterministic_roulette,
    audit_enhancement_prd_pool,
    audit_gacha_board_pools,
    audit_solo_loot_pools,
    audit_weighted_pool,
    build_pool_record,
    evaluate_pool_verdict,
    pick_split_index,
)
from l114_rule_parser import parse_all_rule_sources
from l114_stats_engine import (
    benjamini_hochberg,
    chi2_cdf,
    chi2_sf,
    ks_test_discrete,
    legacy_linear_enhance_expectation,
    pearson_chi2_test,
    prd_absorption_pmf,
    runs_and_autocorr_test,
    solve_prd_slope,
)
from l114_weight_invariants import (
    RULE_SOURCE_PATHS,
    AuditFinding,
    audit_boundary_reachability,
    audit_distribution_samples,
    audit_source_text,
    check_int32_weight_sum,
    chi_square_p_value,
    choose_weighted_safe,
    choose_weighted_tail_bug,
    scan_rule_sources,
    validate_weights,
)

DEFAULT_FIXTURES = Path(__file__).resolve().parent / "l114_drop_pity_fixtures.json"
chi2_survival = chi2_sf
run_statistical_audit = run_dilution_audit

__all__ = [
    "DEFAULT_FIXTURES",
    "SETTLEMENT_DAO_REL",
    "CARD_DRAWS_REL",
    "RULE_SOURCE_PATHS",
    "AuditFinding",
    "chi2_cdf",
    "chi2_sf",
    "chi2_survival",
    "chi_square_p_value",
    "pearson_chi2_test",
    "benjamini_hochberg",
    "ks_test_discrete",
    "runs_and_autocorr_test",
    "prd_absorption_pmf",
    "solve_prd_slope",
    "legacy_linear_enhance_expectation",
    "evaluate_pool_verdict",
    "audit_weighted_pool",
    "audit_gacha_board_pools",
    "audit_enhancement_prd_pool",
    "audit_solo_loot_pools",
    "audit_deterministic_roulette",
    "audit_empirical_log",
    "run_static_audit",
    "run_dilution_audit",
    "run_statistical_audit",
    "evaluate_fixture_mode",
    "matches_drop_condition",
    "classify_pool_scenario",
    "sample_categorical",
    "audit_source_text",
    "scan_rule_sources",
    "validate_weights",
    "check_int32_weight_sum",
    "choose_weighted_safe",
    "choose_weighted_tail_bug",
    "audit_distribution_samples",
    "audit_boundary_reachability",
    "run_full_audit",
    "main",
]


def _apply_bh_fdr(pool_audits: List[Dict[str, Any]], alpha: float) -> None:
    if not pool_audits:
        return
    q_vals = benjamini_hochberg([float(item["p_value"]) for item in pool_audits])
    for item, q_val in zip(pool_audits, q_vals):
        item["bh_fdr_q_value"] = q_val
        if q_val < alpha and item["verdict"] == "PASS":
            item["verdict"] = "FAIL"
            item["reasons"].append(f"BH_FDR_REJECT:q={q_val:.3e}")


def _audit_empirical_batch_record(rec: Dict[str, Any], alpha: float) -> Dict[str, Any]:
    pid = str(rec.get("pool_id", "empirical_batch"))
    cats = [str(c) for c in rec["categories"]]
    probs = [float(p) for p in rec["expected_probs"]]
    if "outcomes" in rec:
        seq = [int(x) for x in rec["outcomes"]]
        counts = [0] * len(cats)
        for idx in seq:
            counts[idx] += 1
        runs_res = runs_and_autocorr_test(seq, pick_split_index(probs))
        n_samples = len(seq)
    else:
        counts = [int(c) for c in rec["counts"]]
        runs_res = {
            "runs_z_score": 0.0,
            "runs_p_value": 1.0,
            "lag1_autocorr": 0.0,
            "lag1_p_value": 1.0,
        }
        n_samples = sum(counts)
    chi2_res = pearson_chi2_test(counts, probs)
    return build_pool_record(
        pid, "empirical_log", "empirical_jsonl", n_samples,
        cats, probs, counts, chi2_res, runs_res, alpha,
    )


def audit_empirical_log(log_path: Path, alpha: float = 0.001) -> List[Dict[str, Any]]:
    """Audit offline empirical JSONL log records with chi2, BH-FDR, and runs/autocorr tests."""
    grouped: Dict[str, Dict[str, Any]] = {}
    results: List[Dict[str, Any]] = []
    for raw_line in log_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line:
            continue
        rec = json.loads(line)
        if "outcomes" in rec or "counts" in rec:
            results.append(_audit_empirical_batch_record(rec, alpha))
            continue
        pid = str(rec.get("pool_id", "empirical_default"))
        bucket = grouped.setdefault(
            pid, {"expected_probs": rec.get("expected_probs"), "events": []}
        )
        if rec.get("expected_probs") and not bucket["expected_probs"]:
            bucket["expected_probs"] = rec["expected_probs"]
        bucket["events"].append(str(rec["outcome"]))

    for pid, data in grouped.items():
        exp_map = data["expected_probs"]
        cats = list(exp_map.keys())
        probs = [float(exp_map[c]) for c in cats]
        idx_map = {c: i for i, c in enumerate(cats)}
        seq = [idx_map[o] for o in data["events"]]
        counts = [0] * len(cats)
        for idx in seq:
            counts[idx] += 1
        chi2_res = pearson_chi2_test(counts, probs)
        runs_res = runs_and_autocorr_test(seq, pick_split_index(probs))
        results.append(
            build_pool_record(
                pid, "empirical_log", "empirical_jsonl", len(seq),
                cats, probs, counts, chi2_res, runs_res, alpha,
            )
        )
    _apply_bh_fdr(results, alpha)
    return results


def _run_all_pool_audits(
    src_map: Dict[str, Dict[str, Any]],
    samples: int,
    rng: random.Random,
    alpha: float,
) -> List[Dict[str, Any]]:
    pool_audits: List[Dict[str, Any]] = []
    stage_cfg = src_map["stage_settlement_dao"]["extracted_config"]
    stage_w = stage_cfg.get("reference_weights", [20.0, 35.0, 25.0, 20.0])
    pool_audits.append(
        audit_weighted_pool(
            "stage_settlement_drop_pool", "stage_settlement_dao",
            ["nothing", "gold", "equipment", "specific_entry"], stage_w, samples, rng, alpha,
        )
    )
    dice_cfg = src_map["reforge_dice_service"]["extracted_config"]
    dice_w = dice_cfg.get("reference_option_weights", [450.0, 280.0, 160.0, 80.0, 30.0])
    pool_audits.append(
        audit_weighted_pool(
            "reforge_dice_option_pool", "reforge_dice_service",
            ["ATK_PCT", "CRIT_RATE", "CRIT_DMG", "BOSS_DMG", "PENETRATION"],
            dice_w, samples, rng, alpha,
        )
    )
    tiers = src_map["p12_gacha_board_codec"]["extracted_config"].get("default_tiers", [])
    if tiers:
        pool_audits.extend(audit_gacha_board_pools(tiers, samples, rng, alpha))
    prd_cfg = src_map["enhancement_prd"]["extracted_config"]
    if prd_cfg.get("targets") and prd_cfg.get("caps"):
        pool_audits.append(
            audit_enhancement_prd_pool(
                prd_cfg["targets"][-1], prd_cfg["caps"][-1],
                "enhancement_prd_lv14_to_15", samples, rng, alpha,
            )
        )
        pool_audits.append(
            audit_enhancement_prd_pool(
                prd_cfg["targets"][10], prd_cfg["caps"][10],
                "enhancement_prd_lv10_to_11", samples, rng, alpha,
            )
        )
    solo_cfg = src_map["solo_loot_policy"]["extracted_config"]
    pity_limit = int(solo_cfg.get("default_pity_limit", 12))
    pool_audits.extend(audit_solo_loot_pools(pity_limit, samples, rng, alpha))
    _apply_bh_fdr(pool_audits, alpha)
    return pool_audits


def _build_summary(
    rule_sources: List[Dict[str, Any]],
    pool_audits: List[Dict[str, Any]],
    det_roulette: Dict[str, Any],
    empirical_audits: List[Dict[str, Any]],
    condition_audit: Dict[str, Any],
    weight_audit: Dict[str, Any],
) -> Dict[str, Any]:
    verdicts = [
        *(r["verdict"] for r in rule_sources),
        *(p["verdict"] for p in pool_audits),
        det_roulette["verdict"],
        *(e["verdict"] for e in empirical_audits),
    ]
    fail_cnt, warn_cnt = verdicts.count("FAIL"), verdicts.count("WARN")
    covered = sum(1 for r in rule_sources if r["exists"])
    total_src = len(rule_sources)
    overall = "PASS"
    if fail_cnt > 0:
        overall = "FAIL"
    elif warn_cnt > 0:
        overall = "WARN"
    return {
        "total_sources": total_src,
        "covered_sources": covered,
        "coverage_ratio": round(covered / max(1, total_src), 4),
        "pass_count": verdicts.count("PASS"),
        "warn_count": warn_cnt,
        "fail_count": fail_cnt,
        "static_condition_defects": int(condition_audit["defect_count"]),
        "static_weight_findings": len(weight_audit["findings"]),
        "overall_verdict": overall,
    }


def run_full_audit(
    repo_root: Path,
    samples: int = 200_000,
    alpha: float = 0.001,
    seed: int = 20260401,
    empirical_log: Optional[Path] = None,
) -> Dict[str, Any]:
    """Execute unified 8-source statistical audit, condition audit, and weight invariant scan."""
    t0 = time.perf_counter()
    static_data = parse_all_rule_sources(repo_root)
    src_map = {r["source_id"]: r for r in static_data["rule_sources"]}
    rng = random.Random(seed)
    pool_audits = _run_all_pool_audits(src_map, samples, rng, alpha)
    det_roulette = audit_deterministic_roulette(
        src_map["p12_attendance_roulette"]["extracted_config"]
    )
    empirical_audits = audit_empirical_log(empirical_log, alpha) if empirical_log else []
    condition_audit = run_static_audit(repo_root)
    weight_audit = scan_rule_sources(repo_root)
    summary = _build_summary(
        static_data["rule_sources"],
        pool_audits,
        det_roulette,
        empirical_audits,
        condition_audit,
        weight_audit,
    )
    return {
        "tool": "l114_drop_pity_audit",
        "version": "2.0.0",
        "repo_root": str(repo_root),
        "samples": samples,
        "alpha": alpha,
        "seed": seed,
        "elapsed_seconds": round(time.perf_counter() - t0, 4),
        "summary": summary,
        "rule_sources": static_data["rule_sources"],
        "sql_defaults_audit": static_data["sql_defaults_audit"],
        "legacy_simulator_comparison": static_data["legacy_simulator_comparison"],
        "pool_audits": pool_audits,
        "deterministic_checks": [det_roulette],
        "empirical_log_audits": empirical_audits,
        "settlement_condition_audit": condition_audit,
        "weight_invariant_audit": weight_audit,
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    """CLI entrypoint for unified L114 drop & pity auditor."""
    default_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="L114 unified drop & pity statistical auditor")
    parser.add_argument("--repo-root", type=Path, default=default_root)
    parser.add_argument("--samples", type=int, default=200_000)
    parser.add_argument("--alpha", type=float, default=0.001)
    parser.add_argument("--seed", type=int, default=20260401)
    parser.add_argument("--empirical-log", type=Path, default=None)
    parser.add_argument("--output", "--json-out", dest="output", type=Path, default=None)
    parser.add_argument("--stdout", action="store_true", help="Also print JSON report to stdout")
    parser.add_argument("--strict", action="store_true", help="Exit 1 on static invariant findings")
    args = parser.parse_args(argv)

    report = run_full_audit(
        repo_root=args.repo_root.resolve(),
        samples=args.samples,
        alpha=args.alpha,
        seed=args.seed,
        empirical_log=args.empirical_log,
    )
    payload = json.dumps(report, indent=2, ensure_ascii=False)
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(payload + "\n", encoding="utf-8", newline="\n")
        if args.stdout:
            print(payload)
    else:
        print(payload)
    has_stat_fail = report["summary"]["fail_count"] > 0
    has_static_fail = (
        report["settlement_condition_audit"]["status"] != "PASS"
        or report["weight_invariant_audit"]["status"] != "PASS"
    )
    if has_stat_fail or (args.strict and has_static_fail):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
