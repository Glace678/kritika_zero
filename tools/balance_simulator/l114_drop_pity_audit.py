# 【模块职责】L114 副本结算 DropCondition 稀释静态契约审计与 Pearson 卡方统计门禁。
# 【上游入口与下游输出】只读解析 StageSettlementDao.java 与 StageRewardCardDraws.java 及夹具 JSON，输出 JSON 审计报告。
# 【线程模型与不变量】纯标准库无副作用只读审计，固定随机种子可复现，有效池全空时不发生除零错误。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 -m unittest tools/balance_simulator/l114_test_drop_pity_audit.py 验证。
from __future__ import annotations

import argparse
from bisect import bisect_right
import json
import math
from pathlib import Path
import random
import re

SETTLEMENT_DAO_REL = "server-source/src/main/java/org/jfzr/data/dao/StageSettlementDao.java"
CARD_DRAWS_REL = "server-source/src/main/java/org/jfzr/data/dao/StageRewardCardDraws.java"
DEFAULT_FIXTURES = Path(__file__).resolve().parent / "l114_drop_pity_fixtures.json"
DEFAULT_REPORT = Path(__file__).resolve().parent / "l114_drop_pity_audit_report.json"


def _strip_inline_comment(line: str) -> str:
    idx = line.find("//")
    return line if idx < 0 else line[:idx]


def extract_method_block(lines: list[str], method_name: str) -> tuple[int, int, list[str]]:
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
    post_filter_site: dict,
) -> dict:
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
) -> dict:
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


def run_static_audit(repo_root: Path) -> dict:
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


def _gamma_p_series(a: float, x: float) -> float:
    log_prefactor = -x + a * math.log(x) - math.lgamma(a)
    if log_prefactor < -745.0:
        return 0.0
    ap = a
    term = 1.0 / a
    total = term
    for _ in range(500):
        ap += 1.0
        term *= x / ap
        total += term
        if abs(term) <= abs(total) * 1e-14:
            break
    return min(1.0, max(0.0, total * math.exp(log_prefactor)))


def _gamma_q_cf(a: float, x: float) -> float:
    log_prefactor = -x + a * math.log(x) - math.lgamma(a)
    if log_prefactor < -745.0:
        return 0.0
    tiny = 1e-300
    b = x + 1.0 - a
    c = 1.0 / tiny
    d = 1.0 / b if abs(b) > tiny else 1.0 / tiny
    h = d
    for i in range(1, 500):
        an = -i * (i - a)
        b += 2.0
        d = an * d + b
        d = tiny if abs(d) < tiny else d
        c = b + an / c
        c = tiny if abs(c) < tiny else c
        d = 1.0 / d
        delta = d * c
        h *= delta
        if abs(delta - 1.0) <= 1e-14:
            break
    return min(1.0, max(0.0, math.exp(log_prefactor) * h))


def chi2_survival(chi2: float, df: int) -> float:
    if df <= 0:
        raise ValueError("df must be positive")
    if chi2 <= 0.0:
        return 1.0
    a = 0.5 * df
    x = 0.5 * chi2
    if x < a + 1.0:
        return max(0.0, 1.0 - _gamma_p_series(a, x))
    return _gamma_q_cf(a, x)


def matches_drop_condition(entry: dict, stage_id: str, stage_level: int) -> bool:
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
    matched_infos: list[dict],
    unmatched_infos: list[dict],
) -> str:
    effective_total = sum(max(0.0, float(v)) for v in base_weights.values())
    effective_total += sum(max(0.0, float(item["weight"])) for item in matched_infos)
    if effective_total <= 0.0:
        return "EMPTY_EFFECTIVE_POOL"
    if not matched_infos and unmatched_infos:
        return "ALL_DROP_INFOS_UNMATCHED_BASE_ONLY"
    if unmatched_infos:
        return "PARTIAL_MISMATCH_DENOMINATOR_INFLATION"
    return "CLEAN_MATCHED_POOL"


def sample_categorical(keys: list[str], weights: list[float], samples: int, seed: int) -> dict[str, int]:
    counts = {k: 0 for k in keys}
    cumulative = []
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


def _build_expected_pool(fixture: dict) -> tuple[str, dict[str, float], list[dict], list[dict]]:
    stage_id = str(fixture["stage_id"])
    stage_level = int(fixture["stage_level"])
    base_weights = {k: max(0.0, float(v)) for k, v in fixture["base_weights"].items()}
    matched, unmatched = [], []
    for item in fixture.get("drop_infos", []):
        bucket = matched if matches_drop_condition(item, stage_id, stage_level) else unmatched
        bucket.append(item)
    scenario = classify_pool_scenario(base_weights, matched, unmatched)
    return scenario, base_weights, matched, unmatched


def _empty_pool_report(fixture_name: str, mode: str, scenario: str, samples: int, alpha: float) -> dict:
    return {
        "fixture": fixture_name,
        "mode": mode,
        "pool_scenario": scenario,
        "samples": samples,
        "alpha": alpha,
        "effective_total_weight": 0.0,
        "expected_distribution": {},
        "observed_counts": {"Nothing": samples},
        "observed_rates": {"Nothing": 1.0 if samples > 0 else 0.0},
        "chi2": 0.0,
        "df": 0,
        "p_value": 1.0,
        "empty_rate_expected": 1.0,
        "empty_rate_observed": 1.0 if samples > 0 else 0.0,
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
    p_value = chi2_survival(chi2, df)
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
    unmatched: list[dict],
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


def evaluate_fixture_mode(fixture_name: str, fixture: dict, mode: str) -> dict:
    if mode not in ("post_filter", "pre_filter"):
        raise ValueError(f"Unsupported mode: {mode}")
    samples = int(fixture.get("samples", 200000))
    alpha = float(fixture.get("alpha", 0.001))
    seed = int(fixture.get("seed_post_filter" if mode == "post_filter" else "seed_pre_filter", 114001))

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

    chi2, df, p_value, unexpected_empty, status = _compute_chi2_metrics(
        expected_probs, observed_counts, samples, alpha
    )
    exp_nothing = expected_probs.get("Nothing", 0.0)
    obs_nothing = observed_counts.get("Nothing", 0) / samples
    rel_inflation = _relative_inflation_pct(obs_nothing, exp_nothing)
    return {
        "fixture": fixture_name, "mode": mode, "pool_scenario": scenario,
        "samples": samples, "alpha": alpha, "seed": seed,
        "effective_total_weight": effective_total, "post_filter_total_weight": sum(draw_weights),
        "expected_distribution": {k: round(v, 6) for k, v in expected_probs.items()},
        "observed_counts": observed_counts,
        "observed_rates": {k: round(v / samples, 6) for k, v in observed_counts.items()},
        "chi2": round(chi2, 4), "df": df, "p_value": p_value,
        "empty_rate_expected": round(exp_nothing, 6), "empty_rate_observed": round(obs_nothing, 6),
        "empty_rate_delta_pp": round((obs_nothing - exp_nothing) * 100.0, 4),
        "empty_rate_relative_inflation_pct": round(rel_inflation, 4),
        "unexpected_empty_count": unexpected_empty, "status": status,
    }


def run_statistical_audit(fixtures_path: Path) -> dict:
    payload = json.loads(fixtures_path.read_text(encoding="utf-8"))
    results = {}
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


def run_full_audit(repo_root: Path, fixtures_path: Path = DEFAULT_FIXTURES) -> dict:
    static_report = run_static_audit(repo_root)
    stat_report = run_statistical_audit(fixtures_path)
    overall = (
        "PASS"
        if static_report["status"] == "PASS" and stat_report["pre_filter_control_status"] == "PASS"
        else "FAIL"
    )
    return {
        "audit_id": "L114_STAGE_SETTLEMENT_DROP_CONDITION_DILUTION",
        "overall_status": overall,
        "static_audit": static_report,
        "statistical_audit": stat_report,
    }


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="L114 副本结算 DropCondition 稀释静态契约与卡方统计审计器"
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="仓库根目录路径",
    )
    parser.add_argument(
        "--fixtures",
        type=Path,
        default=DEFAULT_FIXTURES,
        help="对照夹具 JSON 路径",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=DEFAULT_REPORT,
        help="审计报告 JSON 输出路径",
    )
    parser.add_argument(
        "--stdout",
        action="store_true",
        help="同时将 JSON 报告打印到标准输出",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    report = run_full_audit(args.repo_root.resolve(), args.fixtures.resolve())
    args.output.parent.mkdir(parents=True, exist_ok=True)
    rendered = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    args.output.write_text(rendered, encoding="utf-8")
    if args.stdout:
        print(rendered, end="")
    return 0 if report["overall_status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
