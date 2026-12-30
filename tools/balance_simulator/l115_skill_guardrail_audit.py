# 【模块职责】只读审计服务端技能/投射物目录契约与原版 XML，检测倍率越界、0 冷却与多段回退跳变风险。
# 【上游入口与下游输出】供 L115 仿真器或 CLI 只读调用；输出结构化 JSON 风险清单与 5 类畸变注入校验结果。
# 【线程模型与不变量】纯只读解析源码与 XML，不修改任何 src/main/ 文件或原版表；离线无 XML 时自动切换契约+合成夹具模式。
# 【安全修改指南】调整阈值、Z-score 双重判定或契约解析正则后，需同步运行 test_l115_skill_guardrail_audit.py 与可读性门禁。

#!/usr/bin/env python3
"""Read-only L115 skill guardrail auditor for multiplier, zero-CD, and multi-hit fallback risks."""

from __future__ import annotations

import argparse
from dataclasses import dataclass, field
import json
import math
from pathlib import Path
import re
import statistics
import sys

_HERE = str(Path(__file__).resolve().parent)
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)
from l115_xml_catalog_reader import SkillRecord, load_xml_skills as _read_xml_skills  # noqa: E402

COMBAT_REL = Path("src/main/java/org/jfzr/combat")
PER_HIT_WARN_RATE = 50.0
TOTAL_WARN_RATE = 500.0
EX_PER_HIT_WARN_RATE = 100.0
EX_TOTAL_WARN_RATE = 1000.0
PER_HIT_EXTREME_RATE = 500.0
TOTAL_EXTREME_RATE = 5000.0
ZSCORE_OUTLIER_THRESHOLD = 3.0
MIN_COHORT_FOR_ZSCORE = 4
PROJECTILE_SEGMENT_WARN_RAW = 5000.0
DEFAULT_ATTACK_NUM_CAP = 256
DEFAULT_MAX_PROJECTILE_RATE = 100_000.0
DEFAULT_GLOBAL_LOCK_NS = 150_000_000
DEFAULT_MAX_GLOBAL_LOCK_NS = 500_000_000


@dataclass(frozen=True)
class SourceContracts:
    max_attack_num: int
    has_power_upper_bound: bool
    allows_zero_cooldown: bool
    silently_drops_over_cap: bool
    max_projectile_rate: float
    global_cooldown_nanos: int
    max_global_lock_nanos: int
    fallback_no_projectile_scale: float
    fallback_mismatch_splits_by_hits: bool
    gaps: tuple[dict[str, object], ...] = field(default_factory=tuple)

    def theoretical_zero_cd_cps(self) -> float:
        if self.global_cooldown_nanos <= 0:
            return 0.0
        return round(1_000_000_000.0 / self.global_cooldown_nanos, 2)


def _extract_number(pattern: str, text: str, default: float) -> float:
    match = re.search(pattern, text)
    return float(match.group(1).replace("_", "")) if match else default


def _gap(gap_id: str, filename: str, severity: str, detail: str) -> dict[str, object]:
    return {"gap_id": gap_id, "file": filename, "severity": severity, "detail": detail}


def _build_contract_gaps(
    max_num: int, has_upper: bool, allows_zero: bool, drops_over: bool,
    max_proj: float, global_ns: int, max_global_ns: int, no_proj_scale: float, splits: bool,
) -> tuple[dict[str, object], ...]:
    gaps: list[dict[str, object]] = []
    if not has_upper:
        gaps.append(_gap(
            "missing_power_rate_upper_bound", "RegisteredSkillCatalog.java", "high",
            "AttackPowerRate/AttackPowerRatePerLevel lack finite upper bound check.",
        ))
    if allows_zero:
        cps = round(1_000_000_000.0 / max(1, global_ns), 2)
        gaps.append(_gap(
            "allows_zero_cooldown_active", "RegisteredSkillCatalog.java", "high",
            f"Accepts Cooldown==0 ACTIVE skills; throttled only by {global_ns / 1e6:.0f}ms-"
            f"{max_global_ns / 1e6:.0f}ms global lock ({cps} casts/s peak).",
        ))
    if drops_over and max_num < 290:
        gaps.append(_gap(
            "attack_num_cap_truncates_290_hit", "RegisteredSkillCatalog.java", "medium",
            f"count > {max_num} returns null and silently drops 290-hit skills.",
        ))
    if max_proj > PROJECTILE_SEGMENT_WARN_RAW:
        gaps.append(_gap(
            "excessive_projectile_rate_cap", "RegisteredProjectileCatalog.java", "high",
            f"MAX_PROJECTILE_RATE={max_proj:.1f} ({max_proj / 100.0:.1f}x/hit) allows x10/x100 "
            "missing-division anomalies to register silently.",
        ))
    if no_proj_scale == 1.0 and splits:
        gaps.append(_gap(
            "multihit_fallback_semantic_split", "SkillCast.java", "high",
            "fallbackRateScale returns 1.0 without projectiles vs 1.0/hits on mismatch, "
            "causing hits-fold total damage jump when adding/removing projectile XML.",
        ))
    return tuple(gaps)


def audit_source_contracts(server_source_root: Path) -> SourceContracts:
    combat_dir = server_source_root / COMBAT_REL
    skill_src = (combat_dir / "RegisteredSkillCatalog.java").read_text(encoding="utf-8")
    proj_src = (combat_dir / "RegisteredProjectileCatalog.java").read_text(encoding="utf-8")
    cast_src = (combat_dir / "SkillCast.java").read_text(encoding="utf-8")

    max_num = int(_extract_number(r"count\s*>\s*(\d+)", skill_src, DEFAULT_ATTACK_NUM_CAP))
    has_upper = bool(re.search(r"power\s*>\s*[0-9A-Z_]+|growth\s*>\s*[0-9A-Z_]+", skill_src))
    allows_zero = bool(re.search(r"cooldown\s*<\s*0\b", skill_src)) and not bool(
        re.search(r"cooldown\s*<=\s*0\b", skill_src)
    )
    drops_over = bool(re.search(r"count\s*>\s*\d+[\s\S]{0,400}?return\s+null;", skill_src))
    max_proj = _extract_number(
        r"MAX_PROJECTILE_RATE\s*=\s*([0-9_]+(?:\.[0-9_]+)?)", proj_src, DEFAULT_MAX_PROJECTILE_RATE
    )
    global_ns = int(_extract_number(r"GLOBAL_COOLDOWN_NANOS\s*=\s*([0-9_]+)L?", cast_src, DEFAULT_GLOBAL_LOCK_NS))
    max_global_ns = int(
        _extract_number(r"MAX_GLOBAL_LOCK_NANOS\s*=\s*([0-9_]+)L?", cast_src, DEFAULT_MAX_GLOBAL_LOCK_NS)
    )
    no_proj_re = r"projectile\.isEmpty\(\)\s*&&\s*!untrustedFallback[\s\S]{0,80}?return\s+1d;"
    no_proj_scale = 1.0 if re.search(no_proj_re, cast_src) else 0.0
    splits = bool(re.search(r"return\s+1d\s*/\s*definition\.hits;", cast_src))
    gaps = _build_contract_gaps(
        max_num, has_upper, allows_zero, drops_over, max_proj, global_ns, max_global_ns, no_proj_scale, splits
    )
    return SourceContracts(
        max_num, has_upper, allows_zero, drops_over, max_proj,
        global_ns, max_global_ns, no_proj_scale, splits, gaps,
    )


def load_xml_skills(resource_root: Path, contracts: SourceContracts) -> list[SkillRecord]:
    return _read_xml_skills(resource_root, contracts.max_projectile_rate)


def _effective_multipliers(skill: SkillRecord, max_proj_rate: float) -> tuple[float, float, str]:
    base = skill.max_level_base_rate()
    proj = skill.projectile_rates
    mapped = (
        not skill.untrusted_projectile
        and len(proj) == skill.hits
        and all(math.isfinite(r) and 0.0 < r <= max_proj_rate for r in proj)
    )
    if mapped:
        per_seg = [base * (r / 100.0) for r in proj]
        return max(per_seg), sum(per_seg), "mapped_projectile"
    if not proj and not skill.untrusted_projectile:
        return base, base * skill.hits, "no_projectile_fallback_1x_per_hit"
    return base / max(1, skill.hits), base, "mismatch_or_untrusted_split_by_hits"


def _leave_one_out_zscore(value: float, peers: list[float]) -> float:
    if len(peers) < 2:
        return 0.0
    mean = statistics.fmean(peers)
    stdev = statistics.stdev(peers)
    if stdev <= 1e-9:
        return math.inf if abs(value - mean) > 1e-9 else 0.0
    return (value - mean) / stdev


def _check_multiplier_risk(
    skill: SkillRecord, per_hit: float, total: float,
    class_totals: dict[str, list[tuple[str, float]]],
    class_per_hits: dict[str, list[tuple[str, float]]],
) -> dict[str, object] | None:
    per_hit_limit = EX_PER_HIT_WARN_RATE if skill.is_ex_or_awakening() else PER_HIT_WARN_RATE
    total_limit = EX_TOTAL_WARN_RATE if skill.is_ex_or_awakening() else TOTAL_WARN_RATE
    if not (per_hit > per_hit_limit or total > total_limit):
        return None
    peer_totals = [v for sid, v in class_totals[skill.owner_class] if sid != skill.skill_id]
    peer_hits = [v for sid, v in class_per_hits[skill.owner_class] if sid != skill.skill_id]
    z_max = max(_leave_one_out_zscore(total, peer_totals), _leave_one_out_zscore(per_hit, peer_hits))
    cohort_size = len(class_totals[skill.owner_class])
    extreme_abs = per_hit > PER_HIT_EXTREME_RATE or total > TOTAL_EXTREME_RATE
    is_outlier = z_max >= ZSCORE_OUTLIER_THRESHOLD if cohort_size >= MIN_COHORT_FOR_ZSCORE else True
    if not (is_outlier or extreme_abs):
        return None
    return {
        "category": "multiplier_overflow",
        "skill_id": skill.skill_id,
        "owner_class": skill.owner_class,
        "severity": "critical" if extreme_abs or z_max >= 5.0 else "high",
        "max_per_hit_rate": round(per_hit, 3),
        "total_rate": round(total, 3),
        "class_z_score": round(z_max, 3) if math.isfinite(z_max) else 999.0,
        "is_ex_or_awakening": skill.is_ex_or_awakening(),
    }


def _check_projectile_risk(skill: SkillRecord, max_proj_rate: float) -> dict[str, object] | None:
    if not skill.projectile_rates:
        return None
    bad = [r for r in skill.projectile_rates if not math.isfinite(r) or r <= 0.0 or r > max_proj_rate]
    high = [r for r in skill.projectile_rates if math.isfinite(r) and r > PROJECTILE_SEGMENT_WARN_RAW]
    if not bad and not high:
        return None
    top = max(high) if high else 0.0
    return {
        "category": "projectile_rate_overflow",
        "skill_id": skill.skill_id,
        "owner_class": skill.owner_class,
        "severity": "critical" if bad or top >= 10_000.0 else "high",
        "max_projectile_raw_rate": round(top, 3),
        "max_projectile_effective_scale": round(top / 100.0, 3),
        "invalid_rate_count": len(bad),
        "server_cap": max_proj_rate,
    }


def _evaluate_skill_risks(
    skill: SkillRecord, per_hit: float, total: float, mode: str,
    contracts: SourceContracts,
    class_totals: dict[str, list[tuple[str, float]]],
    class_per_hits: dict[str, list[tuple[str, float]]],
) -> list[dict[str, object]]:
    found: list[dict[str, object]] = []
    mult_risk = _check_multiplier_risk(skill, per_hit, total, class_totals, class_per_hits)
    if mult_risk is not None:
        found.append(mult_risk)
    if skill.cooldown == 0.0 and not skill.is_basic():
        found.append({
            "category": "zero_cooldown_non_basic",
            "skill_id": skill.skill_id,
            "owner_class": skill.owner_class,
            "severity": "high",
            "cooldown": skill.cooldown,
            "global_lock_ms": round(contracts.global_cooldown_nanos / 1e6, 2),
            "theoretical_peak_casts_per_sec": contracts.theoretical_zero_cd_cps(),
        })
    if skill.hits > contracts.max_attack_num:
        found.append({
            "category": "attack_num_over_cap",
            "skill_id": skill.skill_id,
            "owner_class": skill.owner_class,
            "severity": "high",
            "hits": skill.hits,
            "server_attack_num_cap": contracts.max_attack_num,
            "silently_dropped": contracts.silently_drops_over_cap,
        })
    if skill.hits > 1 and mode != "mapped_projectile":
        found.append({
            "category": "multihit_fallback_jump",
            "skill_id": skill.skill_id,
            "owner_class": skill.owner_class,
            "severity": "high",
            "hits": skill.hits,
            "projectile_entries": len(skill.projectile_rates),
            "fallback_mode": mode,
            "jump_factor_if_toggled": skill.hits,
            "suspected_doubled_hits": (
                len(skill.projectile_rates) > 0 and skill.hits == 2 * len(skill.projectile_rates)
            ),
        })
    proj_risk = _check_projectile_risk(skill, contracts.max_projectile_rate)
    if proj_risk is not None:
        found.append(proj_risk)
    return found


def audit_skills(skills: list[SkillRecord], contracts: SourceContracts) -> dict[str, object]:
    metrics: dict[str, tuple[float, float, str]] = {}
    class_totals: dict[str, list[tuple[str, float]]] = {}
    class_per_hits: dict[str, list[tuple[str, float]]] = {}
    for skill in skills:
        per_hit, total, mode = _effective_multipliers(skill, contracts.max_projectile_rate)
        metrics[skill.skill_id] = (per_hit, total, mode)
        class_totals.setdefault(skill.owner_class, []).append((skill.skill_id, total))
        class_per_hits.setdefault(skill.owner_class, []).append((skill.skill_id, per_hit))

    findings: list[dict[str, object]] = []
    for skill in skills:
        per_hit, total, mode = metrics[skill.skill_id]
        findings.extend(
            _evaluate_skill_risks(skill, per_hit, total, mode, contracts, class_totals, class_per_hits)
        )
    by_category: dict[str, int] = {}
    for finding in findings:
        cat = str(finding["category"])
        by_category[cat] = by_category.get(cat, 0) + 1
    return {
        "skills_scanned": len(skills),
        "finding_count": len(findings),
        "counts_by_category": by_category,
        "findings": findings,
    }


def build_baseline_skills() -> list[SkillRecord]:
    return [
        SkillRecord("Warrior_Normal_Combo1", "Warrior", 1, 1, 120.0, 0.0, 0.0, 0.0),
        SkillRecord("Warrior_Slash", "Warrior", 1, 10, 400.0, 40.0, 0.05, 4.0),
        SkillRecord("Warrior_Whirlwind", "Warrior", 4, 10, 600.0, 60.0, 0.10, 8.0, 0.0, (25.0,) * 4),
        SkillRecord("Warrior_CrossCut", "Warrior", 2, 10, 800.0, 80.0, 0.12, 10.0, 0.0, (50.0, 50.0)),
        SkillRecord("Warrior_HeavySmash", "Warrior", 1, 10, 1200.0, 120.0, 0.15, 14.0),
        SkillRecord("Warrior_Awaken_Meteor", "Warrior", 1, 10, 2600.0, 250.0, 0.20, 35.0, 100.0),
        SkillRecord("Warrior_EX_Bladestorm", "Warrior", 1, 10, 3400.0, 240.0, 0.25, 45.0, 100.0),
        SkillRecord("Mage_Basic_Bolt", "Mage", 1, 1, 100.0, 0.0, 0.0, 0.0),
        SkillRecord("Mage_Fireball", "Mage", 1, 10, 500.0, 50.0, 0.08, 5.0),
        SkillRecord("Mage_FrostNova", "Mage", 3, 10, 750.0, 70.0, 0.12, 9.0, 0.0, (30.0, 30.0, 40.0)),
        SkillRecord("Mage_EX_Supernova", "Mage", 1, 10, 3200.0, 220.0, 0.25, 40.0, 100.0),
    ]


def _synthetic_distortion_cases() -> list[tuple[str, str, SkillRecord]]:
    return [
        (
            "x10_missing_division", "multiplier_overflow",
            SkillRecord("Warrior_Injected_X10", "Warrior", 1, 10, 12000.0, 1200.0, 0.10, 8.0),
        ),
        (
            "zero_cooldown_active", "zero_cooldown_non_basic",
            SkillRecord("Warrior_Injected_ZeroCD", "Warrior", 1, 10, 500.0, 50.0, 0.05, 0.0),
        ),
        (
            "multihit_count_doubled", "multihit_fallback_jump",
            SkillRecord("Warrior_Injected_DoubleHits", "Warrior", 8, 10, 600.0, 60.0, 0.10, 8.0, 0.0, (25.0,) * 4),
        ),
        (
            "attack_num_290_over_cap", "attack_num_over_cap",
            SkillRecord("Mage_Injected_290Hits", "Mage", 290, 10, 150.0, 15.0, 0.15, 20.0, 0.0, (1.0,) * 290),
        ),
        (
            "projectile_rate_overflow", "projectile_rate_overflow",
            SkillRecord(
                "Mage_Injected_ProjOverflow", "Mage", 2, 10, 400.0, 40.0, 0.10, 10.0, 0.0, (12000.0, 100.0)
            ),
        ),
    ]


def run_synthetic_injection_suite(contracts: SourceContracts) -> dict[str, object]:
    baseline = build_baseline_skills()
    baseline_audit = audit_skills(baseline, contracts)
    cases = _synthetic_distortion_cases()
    results: list[dict[str, object]] = []
    detected = 0
    for case_name, expected_cat, injected in cases:
        res = audit_skills(baseline + [injected], contracts)
        matched = [
            f for f in res["findings"]
            if f["skill_id"] == injected.skill_id and f["category"] == expected_cat
        ]
        ok = len(matched) > 0
        detected += int(ok)
        results.append({
            "case": case_name,
            "expected_category": expected_cat,
            "detected": ok,
            "matched_findings": matched,
        })
    return {
        "baseline_skills": len(baseline),
        "baseline_false_positives": baseline_audit["finding_count"],
        "injected_cases": len(cases),
        "detected_cases": detected,
        "detection_rate": round(detected / len(cases), 4),
        "cases": results,
    }


def run_audit(server_source_root: Path, resource_root: Path | None = None) -> dict[str, object]:
    contracts = audit_source_contracts(server_source_root)
    synthetic = run_synthetic_injection_suite(contracts)
    has_xml = resource_root is not None and resource_root.is_dir()
    xml_audit = audit_skills(load_xml_skills(resource_root, contracts), contracts) if has_xml else None
    mode = "source_contract_xml_and_synthetic" if has_xml else "offline_contract_and_synthetic"
    return {
        "mode": mode,
        "server_source_root": str(server_source_root),
        "resource_root": str(resource_root) if has_xml else None,
        "source_contracts": {
            "max_attack_num": contracts.max_attack_num,
            "has_power_upper_bound": contracts.has_power_upper_bound,
            "allows_zero_cooldown": contracts.allows_zero_cooldown,
            "silently_drops_over_cap": contracts.silently_drops_over_cap,
            "max_projectile_rate": contracts.max_projectile_rate,
            "global_cooldown_ms": round(contracts.global_cooldown_nanos / 1e6, 2),
            "max_global_lock_ms": round(contracts.max_global_lock_nanos / 1e6, 2),
            "theoretical_zero_cd_casts_per_sec": contracts.theoretical_zero_cd_cps(),
            "fallback_no_projectile_scale": contracts.fallback_no_projectile_scale,
            "fallback_mismatch_splits_by_hits": contracts.fallback_mismatch_splits_by_hits,
            "gap_count": len(contracts.gaps),
            "gaps": list(contracts.gaps),
        },
        "xml_audit": xml_audit,
        "synthetic_injection_check": synthetic,
        "gate_passed": (
            synthetic["detection_rate"] == 1.0 and synthetic["baseline_false_positives"] == 0
        ),
    }


def main(argv: list[str] | None = None) -> int:
    default_server = Path(__file__).resolve().parents[2] / "server-source"
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-source", type=Path, default=default_server)
    parser.add_argument("--resource-root", type=Path, default=None)
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--fail-on-findings", action="store_true")
    args = parser.parse_args(argv)
    report = run_audit(args.server_source, args.resource_root)
    payload = json.dumps(report, indent=2, ensure_ascii=False)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(payload + "\n", encoding="utf-8")
    else:
        print(payload)
    if not report["gate_passed"]:
        return 1
    if args.fail_on_findings and report["xml_audit"] and report["xml_audit"]["finding_count"] > 0:
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
