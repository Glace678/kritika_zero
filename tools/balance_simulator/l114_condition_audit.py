# 【模块职责】L114 副本结算 DropCondition 预过滤静态契约审计与后过滤稀释统计对照模块。
# 【上游入口与下游输出】供 l114_drop_pity_audit 与单测调用；只读解析 StageSettlementDao/StageRewardCardDraws 与夹具 JSON。
# 【线程模型与不变量】纯标准库无副作用只读审计，固定随机种子可复现，有效池全空时不发生除零错误。
# 【安全修改指南】改动静态检查或稀释对照逻辑后运行 python3 -m unittest tools/balance_simulator/l114_test_drop_pity_audit.py。
"""Static DropCondition pre-filter contract audit and dilution comparator for L114."""

from __future__ import annotations

from bisect import bisect_right
import json
from pathlib import Path
import random
import re
import sys
from typing import Any

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from l114_stats_engine import chi2_sf

SETTLEMENT_DAO_REL = "server-source/src/main/java/org/jfzr/data/dao/StageSettlementDao.java"
CARD_DRAWS_REL = "server-source/src/main/java/org/jfzr/data/dao/StageRewardCardDraws.java"


def _strip_inline_comment(line: str) -> str:
    idx = line.find("//")
    return line if idx < 0 else line[:idx]


def extract_method_block(lines: list[str], method_name: str) -> tuple[int, int, list[str]]:
    """Locate a Java method declaration and return (start_line, end_line, block_lines)."""
    decl_re = re.compile(
        rf"^\s*(?:(?:public|private|protected|static|final)\s+)*"
        rf"[\w.<>\[\], ?]+\s+{re.escape(method_name)}\s*\("
    )
    start_idx = -1
    for i, raw in enumerate(lines):
        code = _strip_inline_comment(raw).strip()
        if not code or code.startswith("*") or code.startswith("return "):
            continue
        if decl_re.search(code):
            start_idx = i
            break
    if start_idx < 0:
        raise ValueError(f"Method not found: {method_name}")
    depth = 0
    seen_brace = False
    end_idx = start_idx
    for j in range(start_idx, len(lines)):
        code = _strip_inline_comment(lines[j])
        depth += code.count("{") - code.count("}")
        if "{" in code:
            seen_brace = True
        if seen_brace and depth == 0:
            end_idx = j
            break
    return start_idx + 1, end_idx + 1, lines[start_idx : end_idx + 1]


def find_first_line(block: list[str], start_line: int, pattern: str) -> int | None:
    """Return 1-based line number of first regex match within block, ignoring // comments."""
    regex = re.compile(pattern)
    for offset, raw in enumerate(block):
        if regex.search(_strip_inline_comment(raw)):
            return start_line + offset
    return None


def audit_draw_method(
    lines: list[str],
    rel_path: str,
    method_name: str,
    drop_infos_pat: str,
    weights_pat: str,
    choose_pat: str,
    post_filter_site: dict[str, Any],
) -> dict[str, Any]:
    """Check whether filterMatchingDropInfos runs before weights construction in a draw method."""
    start_line, end_line, block = extract_method_block(lines, method_name)
    drop_line = find_first_line(block, start_line, drop_infos_pat)
    weights_line = find_first_line(block, start_line, weights_pat)
    choose_line = find_first_line(block, start_line, choose_pat)
    pre_filter_line = find_first_line(block, start_line, r"filterMatchingDropInfos\s*\(")
    pre_filtered = (
        pre_filter_line is not None
        and weights_line is not None
        and pre_filter_line < weights_line
    )
    status = "PASS" if pre_filtered else "FAIL"
    line_span = (
        f"L{drop_line}-{choose_line}"
        if drop_line is not None and choose_line is not None
        else f"L{start_line}-{end_line}"
    )
    finding = (
        "weights 构建前已调用 filterMatchingDropInfos 预过滤 DropCondition"
        if pre_filtered
        else "构建 weights 前未调用 filterMatchingDropInfos，存在他关/等级不匹配条目稀释有效掉率"
    )
    return {
        "file": rel_path,
        "method": method_name,
        "method_range": f"L{start_line}-{end_line}",
        "defect_range": line_span,
        "drop_infos_line": drop_line,
        "weights_line": weights_line,
        "choose_line": choose_line,
        "pre_filter_line": pre_filter_line,
        "pre_filtered": pre_filtered,
        "post_filter_site": post_filter_site,
        "status": status,
        "finding": finding,
    }


def audit_post_filter_site(
    lines: list[str],
    rel_path: str,
    method_name: str,
    guard_pat: str,
    empty_pat: str,
) -> dict[str, Any]:
    """Locate downstream post-filter guard and emptyReward fallback site."""
    start_line, end_line, block = extract_method_block(lines, method_name)
    guard_line = find_first_line(block, start_line, guard_pat)
    empty_line = find_first_line(block, start_line, empty_pat)
    return {
        "file": rel_path,
        "method": method_name,
        "method_range": f"L{start_line}-{end_line}",
        "guard_line": guard_line,
        "empty_return_line": empty_line,
        "present": guard_line is not None and empty_line is not None,
    }


def run_static_audit(repo_root: Path) -> dict[str, Any]:
    """Audit StageSettlementDao.sample and sampleSingleCategory for DropCondition pre-filtering."""
    dao_path = repo_root / SETTLEMENT_DAO_REL
    draws_path = repo_root / CARD_DRAWS_REL
    dao_lines = dao_path.read_text(encoding="utf-8").splitlines()
    draws_lines = draws_path.read_text(encoding="utf-8").splitlines()

    card_post = audit_post_filter_site(
        draws_lines,
        CARD_DRAWS_REL,
        "sampleSpecificSettlementReward",
        r"!\s*permitsStage\s*\(",
        r"emptyReward\s*\(",
    )
    cat_post = audit_post_filter_site(
        dao_lines,
        SETTLEMENT_DAO_REL,
        "resolveCategoryPick",
        r"!\s*MonsterCategoryDrops\.matchesDropCondition\s*\(",
        r"emptyReward\s*\(",
    )
    checks = [
        audit_draw_method(
            dao_lines,
            SETTLEMENT_DAO_REL,
            "sample",
            r'table\.child\("DropInfos"\)\.children\(\)',
            r"List<Double>\s+weights\s*=",
            r"MonsterCategoryDrops\.chooseWeighted\s*\(",
            card_post,
        ),
        audit_draw_method(
            dao_lines,
            SETTLEMENT_DAO_REL,
            "sampleSingleCategory",
            r'category\.child\("DropInfos"\)\.children\(\)',
            r"List<Double>\s+weights\s*=",
            r"MonsterCategoryDrops\.chooseWeighted\s*\(",
            cat_post,
        ),
    ]
    defects = [item for item in checks if item["status"] != "PASS"]
    return {
        "status": "PASS" if not defects else "FAIL",
        "checked_files": [SETTLEMENT_DAO_REL, CARD_DRAWS_REL],
        "checks": checks,
        "defect_count": len(defects),
        "defects": defects,
    }


def matches_drop_condition(entry: dict[str, Any], stage_id: str, stage_level: int) -> bool:
    """Evaluate DropCondition stage_ids and level_range predicates."""
    normalized = stage_id.strip()
    stage_ids = [s.strip() for s in entry.get("stage_ids", []) if s and s.strip()]
    if stage_ids and normalized not in stage_ids:
        return False
    level_range = entry.get("level_range")
    if level_range and len(level_range) == 2:
        low, high = int(level_range[0]), int(level_range[1])
        if stage_level < low or stage_level > high:
            return False
    return True


def classify_pool_scenario(
    base_weights: dict[str, float],
    matched_infos: list[dict[str, Any]],
    unmatched_infos: list[dict[str, Any]],
) -> str:
    """Classify fixture pool into empty, base-only, partial-mismatch, or clean."""
    effective_total = sum(max(0.0, float(v)) for v in base_weights.values())
    effective_total += sum(max(0.0, float(item["weight"])) for item in matched_infos)
    if effective_total <= 0.0:
        return "EMPTY_EFFECTIVE_POOL"
    if not matched_infos and unmatched_infos:
        return "ALL_DROP_INFOS_UNMATCHED_BASE_ONLY"
    if unmatched_infos:
        return "PARTIAL_MISMATCH_DENOMINATOR_INFLATION"
    return "CLEAN_MATCHED_POOL"


def sample_categorical(
    keys: list[str], weights: list[float], samples: int, seed: int
) -> dict[str, int]:
    """Deterministic categorical sampler using cumulative weights and bisect_right."""
    counts = {k: 0 for k in keys}
    cumulative: list[float] = []
    running = 0.0
    for weight in weights:
        running += max(0.0, weight)
        cumulative.append(running)
    if running <= 0.0 or samples <= 0:
        return counts
    rng = random.Random(seed)
    last_idx = len(keys) - 1
    for _ in range(samples):
        roll = rng.random() * running
        idx = bisect_right(cumulative, roll)
        picked = keys[last_idx if idx > last_idx else idx]
        counts[picked] += 1
    return counts


def _build_expected_pool(
    fixture: dict[str, Any],
) -> tuple[str, dict[str, float], list[dict[str, Any]], list[dict[str, Any]]]:
    stage_id = str(fixture["stage_id"])
    stage_level = int(fixture["stage_level"])
    base_weights = {k: max(0.0, float(v)) for k, v in fixture["base_weights"].items()}
    matched: list[dict[str, Any]] = []
    unmatched: list[dict[str, Any]] = []
    for item in fixture.get("drop_infos", []):
        bucket = matched if matches_drop_condition(item, stage_id, stage_level) else unmatched
        bucket.append(item)
    scenario = classify_pool_scenario(base_weights, matched, unmatched)
    return scenario, base_weights, matched, unmatched


def _empty_pool_report(
    fixture_name: str, mode: str, scenario: str, samples: int, alpha: float
) -> dict[str, Any]:
    obs_rate = 1.0 if samples > 0 else 0.0
    return {
        "fixture": fixture_name,
        "mode": mode,
        "pool_scenario": scenario,
        "samples": samples,
        "alpha": alpha,
        "effective_total_weight": 0.0,
        "expected_distribution": {},
        "observed_counts": {"Nothing": samples},
        "observed_rates": {"Nothing": obs_rate},
        "chi2": 0.0,
        "df": 0,
        "p_value": 1.0,
        "empty_rate_expected": 1.0,
        "empty_rate_observed": obs_rate,
        "empty_rate_delta_pp": 0.0,
        "empty_rate_relative_inflation_pct": 0.0,
        "unexpected_empty_count": 0,
        "status": "SKIP_EMPTY_POOL",
    }


def _compute_chi2_metrics(
    expected_probs: dict[str, float],
    observed_counts: dict[str, int],
    samples: int,
    alpha: float,
) -> tuple[float, int, float, int, str]:
    positive_keys = [k for k, p in expected_probs.items() if p > 0.0]
    chi2 = 0.0
    for key in positive_keys:
        exp_count = expected_probs[key] * samples
        obs_count = observed_counts.get(key, 0)
        chi2 += ((obs_count - exp_count) ** 2) / exp_count
    unexpected_empty = (
        observed_counts.get("Nothing", 0)
        if expected_probs.get("Nothing", 0.0) <= 0.0
        else 0
    )
    df = max(1, len(positive_keys) - 1)
    if unexpected_empty > 0:
        return chi2, df, 0.0, unexpected_empty, "FAIL"
    p_value = chi2_sf(chi2, df)
    verdict = "PASS" if p_value >= alpha else "FAIL"
    return chi2, df, p_value, 0, verdict


def _relative_inflation_pct(obs_nothing: float, exp_nothing: float) -> float:
    if exp_nothing > 0.0:
        return ((obs_nothing - exp_nothing) / exp_nothing) * 100.0
    if obs_nothing > 0.0:
        return 100.0
    return 0.0


def _collect_draw_pool(
    expected_weights: dict[str, float],
    unmatched: list[dict[str, Any]],
    mode: str,
) -> tuple[list[str], list[float], set[str]]:
    draw_keys = list(expected_weights.keys())
    draw_weights = [expected_weights[k] for k in draw_keys]
    unmatched_ids: set[str] = set()
    if mode != "post_filter":
        return draw_keys, draw_weights, unmatched_ids
    for item in unmatched:
        weight = max(0.0, float(item["weight"]))
        if weight > 0.0:
            draw_keys.append(item["id"])
            draw_weights.append(weight)
            unmatched_ids.add(item["id"])
    return draw_keys, draw_weights, unmatched_ids


def _assemble_fixture_result(
    fixture_name: str,
    mode: str,
    scenario: str,
    samples: int,
    alpha: float,
    seed: int,
    effective_total: float,
    draw_total: float,
    expected_probs: dict[str, float],
    observed_counts: dict[str, int],
) -> dict[str, Any]:
    chi2, df, p_value, unexpected_empty, status = _compute_chi2_metrics(
        expected_probs, observed_counts, samples, alpha
    )
    exp_nothing = expected_probs.get("Nothing", 0.0)
    obs_nothing = observed_counts.get("Nothing", 0) / samples
    rel_inflation = _relative_inflation_pct(obs_nothing, exp_nothing)
    return {
        "fixture": fixture_name,
        "mode": mode,
        "pool_scenario": scenario,
        "samples": samples,
        "alpha": alpha,
        "seed": seed,
        "effective_total_weight": effective_total,
        "post_filter_total_weight": draw_total,
        "expected_distribution": {k: round(v, 6) for k, v in expected_probs.items()},
        "observed_counts": observed_counts,
        "observed_rates": {k: round(v / samples, 6) for k, v in observed_counts.items()},
        "chi2": round(chi2, 4),
        "df": df,
        "p_value": p_value,
        "empty_rate_expected": round(exp_nothing, 6),
        "empty_rate_observed": round(obs_nothing, 6),
        "empty_rate_delta_pp": round((obs_nothing - exp_nothing) * 100.0, 4),
        "empty_rate_relative_inflation_pct": round(rel_inflation, 4),
        "unexpected_empty_count": unexpected_empty,
        "status": status,
    }


def evaluate_fixture_mode(fixture_name: str, fixture: dict[str, Any], mode: str) -> dict[str, Any]:
    """Run Monte Carlo comparison for post_filter vs pre_filter mode on a single fixture."""
    if mode not in ("post_filter", "pre_filter"):
        raise ValueError(f"Unsupported mode: {mode}")
    samples = int(fixture.get("samples", 200000))
    alpha = float(fixture.get("alpha", 0.001))
    seed_key = "seed_post_filter" if mode == "post_filter" else "seed_pre_filter"
    seed = int(fixture.get(seed_key, 114001))

    scenario, base_weights, matched, unmatched = _build_expected_pool(fixture)
    expected_weights = {k: w for k, w in base_weights.items() if w > 0.0}
    for item in matched:
        w = max(0.0, float(item["weight"]))
        if w > 0.0:
            expected_weights[item["id"]] = expected_weights.get(item["id"], 0.0) + w
    effective_total = sum(expected_weights.values())
    if effective_total <= 0.0:
        return _empty_pool_report(fixture_name, mode, scenario, samples, alpha)

    expected_probs = {k: w / effective_total for k, w in expected_weights.items()}
    draw_keys, draw_weights, unmatched_ids = _collect_draw_pool(expected_weights, unmatched, mode)
    raw_counts = sample_categorical(draw_keys, draw_weights, samples, seed)
    observed_counts = {k: raw_counts.get(k, 0) for k in expected_weights}
    leaked_empty = sum(raw_counts.get(uid, 0) for uid in unmatched_ids)
    if leaked_empty > 0:
        observed_counts["Nothing"] = observed_counts.get("Nothing", 0) + leaked_empty

    return _assemble_fixture_result(
        fixture_name,
        mode,
        scenario,
        samples,
        alpha,
        seed,
        effective_total,
        sum(draw_weights),
        expected_probs,
        observed_counts,
    )


def run_dilution_audit(fixtures_path: Path) -> dict[str, Any]:
    """Run post_filter vs pre_filter dilution checks across all fixtures in JSON."""
    payload = json.loads(fixtures_path.read_text(encoding="utf-8"))
    results: dict[str, Any] = {}
    for name, fixture in payload["fixtures"].items():
        results[name] = {
            "description": fixture.get("description", ""),
            "post_filter": evaluate_fixture_mode(name, fixture, "post_filter"),
            "pre_filter": evaluate_fixture_mode(name, fixture, "pre_filter"),
        }
    primary = results["shared_settlement_pool"]
    pre_ok = all(
        item["pre_filter"]["status"] in ("PASS", "SKIP_EMPTY_POOL")
        for item in results.values()
    )
    return {
        "schema_version": payload.get("schema_version", ""),
        "primary_fixture": "shared_settlement_pool",
        "post_filter_reproduced": primary["post_filter"]["status"] == "FAIL",
        "pre_filter_control_status": "PASS" if pre_ok else "FAIL",
        "fixtures": results,
    }
