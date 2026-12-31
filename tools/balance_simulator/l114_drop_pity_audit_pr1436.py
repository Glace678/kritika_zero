# 【模块职责】只读扫描掉落与保底规则源的权重边界不变量，并提供零权重尾项、负权重与高稀有度归零统计守门。
# 【上游入口与下游输出】读取 8 个掉落规则源与 StageSettlementRules.java，输出 JSON 审计报告与 PASS/FAIL 结论。
# 【线程模型与不变量】纯只读无副作用；区分合法零权重占位配置与兜底漏跳零权重尾项，不修改任何存量源码。
# 【安全修改指南（供人类与轻量 AI 阅读）】变动规则或统计阈值后运行 l114_test_drop_pity_audit.py 与 readability_lint.py。
"""Static weight invariant and statistical trap auditor for L114 drop/pity rules."""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
import math
from pathlib import Path
import random
import re
import sys
from typing import Callable, Sequence


INT32_MAX = (1 << 31) - 1

RULE_SOURCE_PATHS = (
    "server-source/src/main/java/org/jfzr/data/dao/MonsterLootDao.java",
    "server-source/src/main/java/org/jfzr/data/dao/MonsterCategoryDrops.java",
    "server-source/src/main/java/org/jfzr/data/dao/MonsterDropRules.java",
    "server-source/src/main/java/org/jfzr/data/dao/MonsterDropGeneration.java",
    "server-source/src/main/java/org/jfzr/data/dao/MonsterLootEquipment.java",
    "server-source/src/main/java/org/jfzr/data/dao/StageSettlementDao.java",
    "server-source/src/main/java/org/jfzr/data/dao/StageRewardCardDraws.java",
    "server-source/src/main/java/org/jfzr/balance/SoloLootPolicy.java",
    "server-source/src/main/java/org/jfzr/data/dao/StageSettlementRules.java",
)

CHOOSE_METHOD_RE = re.compile(r"\bint\s+choose(?:Weighted)?\s*\([^)]*List<Double>")
HAS_POS_METHOD_RE = re.compile(r"\bboolean\s+hasPositiveWeight\s*\(")
TAIL_FALLBACK_RE = re.compile(r"\breturn\s+[A-Za-z_][A-Za-z0-9_]*\.size\(\)\s*-\s*1\s*;")
DROP_NOTHING_RE = re.compile(r'"DropNothingProbability"')
CLAMP_ZERO_RE = re.compile(r"Math\.max\s*\(\s*0(?:\.0)?\s*,")
ASSIGN_VAR_RE = re.compile(r"\bdouble\s+([A-Za-z_][A-Za-z0-9_]*)\s*=")
INT_TOTAL_RE = re.compile(r"\bint\s+([A-Za-z_][A-Za-z0-9_]*)\s*=")
MAP_TO_INT_SUM_RE = re.compile(r"\.mapToInt\s*\([^;]*\)\s*\.sum\s*\(\s*\)")
LEGIT_ZERO_PAIR_RE = re.compile(
    r"List\.of\s*\(\s*randomWeight\s*,\s*uniqueWeight\s*\)"
)


@dataclass(frozen=True)
class AuditFinding:
    """Single static or statistical audit finding."""

    code: str
    severity: str
    path: str
    line: int
    message: str


def _extract_method_span(lines: Sequence[str], start_idx: int) -> tuple[int, str]:
    depth = 0
    seen_open = False
    end_idx = start_idx
    for idx in range(start_idx, len(lines)):
        line = lines[idx]
        code_part = line.split("//", 1)[0]
        depth += code_part.count("{") - code_part.count("}")
        if "{" in code_part:
            seen_open = True
        end_idx = idx
        if seen_open and depth <= 0:
            break
    return end_idx, "\n".join(lines[start_idx : end_idx + 1])


def _scan_choose_fallback(rel_path: str, lines: Sequence[str]) -> list[AuditFinding]:
    findings: list[AuditFinding] = []
    for idx, line in enumerate(lines):
        if not CHOOSE_METHOD_RE.search(line):
            continue
        end_idx, body = _extract_method_span(lines, idx)
        has_last_pos = "lastPositive" in body
        if has_last_pos:
            continue
        for offset in range(idx, end_idx + 1):
            if TAIL_FALLBACK_RE.search(lines[offset]):
                findings.append(
                    AuditFinding(
                        code="ZERO_WEIGHT_TAIL_FALLBACK",
                        severity="FAIL",
                        path=rel_path,
                        line=offset + 1,
                        message="choose fallback returns size()-1 without tracking lastPositive",
                    )
                )
    return findings


def _scan_legitimate_zero_configs(rel_path: str, lines: Sequence[str]) -> list[AuditFinding]:
    findings: list[AuditFinding] = []
    for idx, line in enumerate(lines):
        if not LEGIT_ZERO_PAIR_RE.search(line):
            continue
        window = "\n".join(lines[max(0, idx - 5) : idx + 1])
        if "UniqueType" in window and "RandomType" in window:
            findings.append(
                AuditFinding(
                    code="LEGITIMATE_ZERO_WEIGHT_CONFIG",
                    severity="INFO",
                    path=rel_path,
                    line=idx + 1,
                    message="Legitimate zero-weight placeholder pair (UniqueType/RandomType)",
                )
            )
    return findings


def _scan_has_positive_weight(rel_path: str, lines: Sequence[str]) -> list[AuditFinding]:
    findings: list[AuditFinding] = []
    for idx, line in enumerate(lines):
        if not HAS_POS_METHOD_RE.search(line):
            continue
        end_idx, _ = _extract_method_span(lines, idx)
        for offset in range(idx, end_idx + 1):
            chunk = "\n".join(lines[offset : min(end_idx + 1, offset + 3)])
            if "Double.isFinite" in lines[offset] and "return true;" in chunk:
                findings.append(
                    AuditFinding(
                        code="NEGATIVE_OR_NAN_WEIGHT_PASSTHROUGH",
                        severity="FAIL",
                        path=rel_path,
                        line=offset + 1,
                        message="hasPositiveWeight returns true on negative or non-finite weight",
                    )
                )
    return findings


def _scan_drop_nothing_clamping(rel_path: str, lines: Sequence[str]) -> list[AuditFinding]:
    findings: list[AuditFinding] = []
    for idx, line in enumerate(lines):
        if not DROP_NOTHING_RE.search(line):
            continue
        prev_line = lines[idx - 1] if idx > 0 else ""
        combined = prev_line + "\n" + line
        if CLAMP_ZERO_RE.search(combined):
            continue
        var_match = ASSIGN_VAR_RE.search(line)
        follow = "\n".join(lines[idx + 1 : min(len(lines), idx + 4)])
        if var_match and re.search(rf"Math\.max\s*\(\s*0(?:\.0)?\s*,\s*{var_match.group(1)}\b", follow):
            continue
        findings.append(
            AuditFinding(
                code="UNCLAMPED_DROP_NOTHING_PROBABILITY",
                severity="FAIL",
                path=rel_path,
                line=idx + 1,
                message="DropNothingProbability is not clamped with Math.max(0.0, ...)",
            )
        )
    return findings


def _scan_int32_weight_sum(rel_path: str, lines: Sequence[str]) -> list[AuditFinding]:
    findings: list[AuditFinding] = []
    for idx, line in enumerate(lines):
        if not INT_TOTAL_RE.search(line):
            continue
        snippet = "\n".join(lines[idx : min(len(lines), idx + 5)])
        if MAP_TO_INT_SUM_RE.search(snippet) and "Math.addExact" not in snippet:
            findings.append(
                AuditFinding(
                    code="INT32_WEIGHT_SUM_OVERFLOW_RISK",
                    severity="FAIL",
                    path=rel_path,
                    line=idx + 1,
                    message="32-bit int mapToInt().sum() weight total risks silent overflow",
                )
            )
    return findings


def audit_source_text(rel_path: str, text: str) -> dict[str, object]:
    """Run all static weight invariant scanners on a single Java source text."""
    lines = text.splitlines()
    fail_findings = (
        _scan_choose_fallback(rel_path, lines)
        + _scan_has_positive_weight(rel_path, lines)
        + _scan_drop_nothing_clamping(rel_path, lines)
        + _scan_int32_weight_sum(rel_path, lines)
    )
    info_findings = _scan_legitimate_zero_configs(rel_path, lines)
    codes = {item.code for item in fail_findings}
    return {
        "status": "FAIL" if fail_findings else "PASS",
        "path": rel_path,
        "baseline_flags": {
            "zero_weight_tail_fallback": "ZERO_WEIGHT_TAIL_FALLBACK" in codes,
            "negative_or_nan_weight_passthrough": "NEGATIVE_OR_NAN_WEIGHT_PASSTHROUGH" in codes,
            "unclamped_drop_nothing_probability": "UNCLAMPED_DROP_NOTHING_PROBABILITY" in codes,
            "int32_weight_sum_overflow_risk": "INT32_WEIGHT_SUM_OVERFLOW_RISK" in codes,
        },
        "findings": [asdict(item) for item in fail_findings],
        "info_findings": [asdict(item) for item in info_findings],
    }


def scan_rule_sources(
    repo_root: Path,
    rel_paths: Sequence[str] = RULE_SOURCE_PATHS,
) -> dict[str, object]:
    """Read-only scan across the configured rule sources and StageSettlementRules.java."""
    all_fails: list[dict[str, object]] = []
    all_infos: list[dict[str, object]] = []
    scanned: list[str] = []
    for rel_path in rel_paths:
        target = repo_root / rel_path
        if not target.is_file():
            all_fails.append(
                asdict(
                    AuditFinding(
                        code="MISSING_RULE_SOURCE",
                        severity="FAIL",
                        path=rel_path,
                        line=0,
                        message="Expected rule source file is missing",
                    )
                )
            )
            continue
        scanned.append(rel_path)
        report = audit_source_text(rel_path, target.read_text(encoding="utf-8"))
        all_fails.extend(report["findings"])
        all_infos.extend(report["info_findings"])
    codes = {item["code"] for item in all_fails}
    return {
        "status": "FAIL" if all_fails else "PASS",
        "scanned_files": scanned,
        "baseline_flags": {
            "zero_weight_tail_fallback": "ZERO_WEIGHT_TAIL_FALLBACK" in codes,
            "negative_or_nan_weight_passthrough": "NEGATIVE_OR_NAN_WEIGHT_PASSTHROUGH" in codes,
            "unclamped_drop_nothing_probability": "UNCLAMPED_DROP_NOTHING_PROBABILITY" in codes,
            "int32_weight_sum_overflow_risk": "INT32_WEIGHT_SUM_OVERFLOW_RISK" in codes,
        },
        "findings": all_fails,
        "info_findings": all_infos,
    }


def validate_weights(weights: Sequence[float]) -> list[str]:
    """Validate weight vector against negative, NaN/Inf, and non-positive total invariants."""
    errors: list[str] = []
    if not weights:
        return ["EMPTY_WEIGHTS"]
    total = 0.0
    for idx, weight in enumerate(weights):
        if not math.isfinite(weight) or weight < 0.0:
            errors.append(f"INVALID_WEIGHT_AT_{idx}")
            continue
        total += weight
    if not math.isfinite(total) or total <= 0.0:
        errors.append("NON_POSITIVE_TOTAL_WEIGHT")
    return errors


def check_int32_weight_sum(weights: Sequence[int]) -> dict[str, object]:
    """Detect negative integer weights or 32-bit signed integer sum overflow."""
    total = 0
    for idx, weight in enumerate(weights):
        if weight < 0:
            return {"status": "FAIL", "reason": f"NEGATIVE_INT_WEIGHT_AT_{idx}", "total": total}
        total += weight
    if total <= 0:
        return {"status": "FAIL", "reason": "NON_POSITIVE_INT_TOTAL", "total": total}
    if total > INT32_MAX:
        return {"status": "FAIL", "reason": "INT32_SUM_OVERFLOW", "total": total}
    return {"status": "PASS", "reason": "OK", "total": total}


def choose_weighted_safe(weights: Sequence[float], unit_roll: float) -> int:
    """Reference safe weighted selector tracking lastPositive and rejecting invalid weights."""
    errors = validate_weights(weights)
    if errors:
        raise ValueError(f"Invalid weights: {errors}")
    total = sum(weights)
    last_positive = -1
    for idx, weight in enumerate(weights):
        if weight > 0.0:
            last_positive = idx
    remaining = unit_roll * total
    for idx, weight in enumerate(weights):
        if weight <= 0.0:
            continue
        remaining -= weight
        if remaining < 0.0:
            return idx
    return last_positive


def choose_weighted_tail_bug(weights: Sequence[float], unit_roll: float) -> int:
    """Reproduce StageSettlementRules.java:L153 fallback returning len(weights) - 1."""
    errors = validate_weights(weights)
    if errors:
        raise ValueError(f"Invalid weights: {errors}")
    remaining = unit_roll * sum(weights)
    for idx, weight in enumerate(weights):
        remaining -= weight
        if remaining < 0.0:
            return idx
    return len(weights) - 1


def _gamma_series(a_val: float, x_val: float) -> float:
    term = 1.0 / a_val
    total = term
    for step in range(1, 300):
        term *= x_val / (a_val + step)
        total += term
        if abs(term) < abs(total) * 1e-12:
            break
    log_pref = a_val * math.log(x_val) - x_val - math.lgamma(a_val)
    return min(1.0, max(0.0, total * math.exp(log_pref)))


def _gamma_cf(a_val: float, x_val: float) -> float:
    tiny = 1e-30
    b_val = x_val + 1.0 - a_val
    c_val = 1.0 / tiny
    d_val = 1.0 / max(b_val, tiny)
    h_val = d_val
    for step in range(1, 300):
        an_val = -step * (step - a_val)
        b_val += 2.0
        d_val = an_val * d_val + b_val
        d_val = tiny if abs(d_val) < tiny else d_val
        c_val = b_val + an_val / c_val
        c_val = tiny if abs(c_val) < tiny else c_val
        d_val = 1.0 / d_val
        delta = d_val * c_val
        h_val *= delta
        if abs(delta - 1.0) < 1e-12:
            break
    log_pref = a_val * math.log(x_val) - x_val - math.lgamma(a_val)
    return min(1.0, max(0.0, math.exp(log_pref) * h_val))


def chi_square_p_value(chi2_stat: float, df: int) -> float:
    """Compute upper-tail p-value P(X^2_df >= chi2_stat) using regularized gamma."""
    if df <= 0:
        return 1.0 if chi2_stat <= 0.0 else 0.0
    if chi2_stat <= 0.0:
        return 1.0
    a_val = df / 2.0
    x_val = chi2_stat / 2.0
    if x_val < a_val + 1.0:
        return max(0.0, 1.0 - _gamma_series(a_val, x_val))
    return _gamma_cf(a_val, x_val)


def _check_zero_and_rarity_traps(
    expected_weights: Sequence[float],
    observed_counts: Sequence[int],
    high_rarity_indices: Sequence[int],
) -> list[str]:
    reasons: list[str] = []
    for idx, weight in enumerate(expected_weights):
        if weight == 0.0 and observed_counts[idx] > 0:
            reasons.append(f"ZERO_WEIGHT_ENTRY_HIT_AT_{idx}")
    for idx in high_rarity_indices:
        if idx < 0 or idx >= len(expected_weights):
            reasons.append(f"INVALID_HIGH_RARITY_INDEX_{idx}")
            continue
        if expected_weights[idx] <= 0.0:
            reasons.append(f"HIGH_RARITY_ZEROED_AT_{idx}")
            continue
        if observed_counts[idx] <= 0:
            reasons.append(f"HIGH_RARITY_UNOBSERVED_AT_{idx}")
    return reasons


def audit_distribution_samples(
    expected_weights: Sequence[float],
    observed_counts: Sequence[int],
    alpha: float = 0.001,
    high_rarity_indices: Sequence[int] = (),
) -> dict[str, object]:
    """Audit observed draws with zero-weight guard, rarity guard, and chi-square test."""
    weight_errors = validate_weights(expected_weights)
    if weight_errors or len(expected_weights) != len(observed_counts):
        return {
            "status": "FAIL",
            "reasons": weight_errors or ["LENGTH_MISMATCH"],
            "chi2": None,
            "df": 0,
            "p_value": 0.0,
        }
    total_obs = sum(observed_counts)
    if total_obs <= 0 or any(count < 0 for count in observed_counts):
        return {"status": "FAIL", "reasons": ["INVALID_OBSERVED_COUNTS"], "chi2": None, "df": 0, "p_value": 0.0}
    reasons = _check_zero_and_rarity_traps(expected_weights, observed_counts, high_rarity_indices)
    total_weight = sum(expected_weights)
    chi2_stat = 0.0
    pos_bins = 0
    for weight, obs in zip(expected_weights, observed_counts):
        if weight <= 0.0:
            continue
        pos_bins += 1
        expected = total_obs * (weight / total_weight)
        chi2_stat += ((obs - expected) ** 2) / expected
    df = max(0, pos_bins - 1)
    p_value = chi_square_p_value(chi2_stat, df)
    if df > 0 and p_value < alpha:
        reasons.append("CHI_SQUARE_MISMATCH")
    return {
        "status": "FAIL" if reasons else "PASS",
        "reasons": reasons,
        "chi2": round(chi2_stat, 6),
        "df": df,
        "p_value": p_value,
    }


def audit_boundary_reachability(
    weights: Sequence[float],
    selector: Callable[[Sequence[float], float], int],
    samples: int = 20000,
    seed: int = 114,
) -> dict[str, object]:
    """Verify boundary indices 0 and N-1 are reachable in a positive-weight pool."""
    errors = validate_weights(weights)
    if errors or any(weight <= 0.0 for weight in weights):
        return {"status": "FAIL", "reasons": errors or ["NON_POSITIVE_POOL_ENTRY"]}
    rng = random.Random(seed)
    counts = [0] * len(weights)
    for _ in range(samples):
        counts[selector(weights, rng.random())] += 1
    first_pick = selector(weights, 0.0)
    last_pick = selector(weights, math.nextafter(1.0, 0.0))
    last_idx = len(weights) - 1
    ok = first_pick == 0 and last_pick == last_idx and counts[0] > 0 and counts[last_idx] > 0
    return {
        "status": "PASS" if ok else "FAIL",
        "first_boundary_pick": first_pick,
        "last_boundary_pick": last_pick,
        "first_count": counts[0],
        "last_count": counts[last_idx],
    }


def main(argv: Sequence[str] | None = None) -> int:
    """CLI entrypoint for L114 static weight invariant audit."""
    parser = argparse.ArgumentParser(description="L114 static weight invariant auditor")
    default_root = Path(__file__).resolve().parents[2]
    parser.add_argument("--repo-root", type=Path, default=default_root)
    parser.add_argument("--json-out", type=Path, default=None)
    parser.add_argument("--strict", action="store_true", help="Exit 1 when FAIL findings exist")
    args = parser.parse_args(argv)
    report = scan_rule_sources(args.repo_root)
    payload = json.dumps(report, ensure_ascii=False, indent=2)
    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(payload + "\n", encoding="utf-8", newline="\n")
    print(payload)
    if args.strict and report["status"] != "PASS":
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
