# 【模块职责】实现 5 类数值畸变检测器与人工注入自检套件，保障仿真结果不被异常系数污染。
# 【上游入口与下游输出】由 l115_class_dps_matrix 与验收测试调用；返回逐类检出明细与 5/5 检出率。
# 【线程模型与不变量】纯函数只读检查；不修改被测技能或目标表；每类畸变均有独立可复现用例。
# 【安全修改指南】增改检测阈值须同步更新 test_l115_class_dps_matrix.py 的正反用例，禁止放宽检出率。

"""Five-category numerical distortion detector and injection self-test suite."""

from __future__ import annotations

from dataclasses import asdict, dataclass
import math
from typing import Any, Dict, List, Mapping, Sequence


ANOMALY_KINDS = (
    "x10_coefficient_missing_div",
    "zero_cooldown_loop",
    "negative_armor_underflow",
    "toughness_nan_damage",
    "multihit_count_doubled",
)
X10_RATE_THRESHOLD = 45.0


@dataclass(frozen=True)
class AnomalyFinding:
    kind: str
    severity: str
    target_id: str
    detail: str
    observed_value: str


def _check_single_skill(
    skill: Mapping[str, Any], ref_hits: Mapping[str, int]
) -> List[AnomalyFinding]:
    findings: List[AnomalyFinding] = []
    sid = str(skill.get("skill_id", "UNKNOWN"))
    rate = float(skill.get("attack_power_rate", 0.0))
    cooldown = float(skill.get("cooldown_sec", 0.0))
    hits = int(skill.get("attack_num", 1))
    is_basic = bool(skill.get("is_basic", False))
    if not math.isfinite(rate) or rate <= 0.0:
        findings.append(
            AnomalyFinding(
                "toughness_nan_damage", "CRITICAL", sid,
                "Non-finite or non-positive AttackPowerRate causes toughness/damage NaN", str(rate),
            )
        )
    elif rate >= X10_RATE_THRESHOLD:
        findings.append(
            AnomalyFinding(
                "x10_coefficient_missing_div", "HIGH", sid,
                f"AttackPowerRate={rate:.2f} exceeds normalized ceiling {X10_RATE_THRESHOLD}",
                f"{rate:.4f}",
            )
        )
    if not is_basic and cooldown <= 0.0:
        findings.append(
            AnomalyFinding(
                "zero_cooldown_loop", "HIGH", sid,
                "Active skill has Cooldown <= 0; requires 150ms global lockout clamp", f"{cooldown:.4f}",
            )
        )
    baseline_hits = ref_hits.get(sid)
    if baseline_hits is not None and baseline_hits > 0 and hits >= baseline_hits * 2:
        findings.append(
            AnomalyFinding(
                "multihit_count_doubled", "HIGH", sid,
                f"AttackNum={hits} is >= 2x baseline expected hits ({baseline_hits})", str(hits),
            )
        )
    return findings


def detect_skill_anomalies(
    skills: Sequence[Mapping[str, Any]],
    expected_hits: Mapping[str, int] | None = None,
) -> List[AnomalyFinding]:
    """Inspect skill entries for x10 rate spikes, CD=0 loops, NaN rates, and doubled hit counts."""
    findings: List[AnomalyFinding] = []
    ref_hits = expected_hits or {}
    for skill in skills:
        findings.extend(_check_single_skill(skill, ref_hits))
    return findings


def detect_target_anomalies(target_stats: Mapping[str, float], target_id: str) -> List[AnomalyFinding]:
    """Inspect target stats for negative armor underflow."""
    findings: List[AnomalyFinding] = []
    armor = float(target_stats.get("Armor", 0.0))
    if not math.isfinite(armor) or armor < 0.0:
        findings.append(
            AnomalyFinding(
                "negative_armor_underflow",
                "CRITICAL",
                target_id,
                f"Target Armor={armor} is negative or non-finite; must clamp to >= 0",
                str(armor),
            )
        )
    return findings


def detect_toughness_sample_anomalies(
    toughness_loss: float, target_id: str
) -> List[AnomalyFinding]:
    """Inspect computed toughness loss for NaN / Inf."""
    if not math.isfinite(toughness_loss) or toughness_loss < 0.0:
        return [
            AnomalyFinding(
                "toughness_nan_damage",
                "CRITICAL",
                target_id,
                f"Computed toughness loss is non-finite or negative: {toughness_loss}",
                str(toughness_loss),
            )
        ]
    return []


def _build_injection_cases() -> List[tuple[str, List[AnomalyFinding]]]:
    clean = {"skill_id": "DoomDownSlash", "attack_power_rate": 4.2, "cooldown_sec": 6.5, "attack_num": 3, "is_basic": False}
    ref = {"DoomDownSlash": 3}
    return [
        ("x10_coefficient_missing_div", detect_skill_anomalies([{**clean, "attack_power_rate": 420.0}], ref)),
        ("zero_cooldown_loop", detect_skill_anomalies([{**clean, "cooldown_sec": 0.0}], ref)),
        ("negative_armor_underflow", detect_target_anomalies({"Armor": -1500.0}, "Boss_Lv70")),
        ("toughness_nan_damage", detect_toughness_sample_anomalies(float("nan"), "Boss_Lv70")),
        ("multihit_count_doubled", detect_skill_anomalies([{**clean, "attack_num": 6}], ref)),
    ]


def run_injection_self_test() -> Dict[str, Any]:
    """Inject all 5 canonical numerical anomalies and verify 100% detection rate."""
    results: List[Dict[str, Any]] = []
    detected_count = 0
    for expected_kind, findings in _build_injection_cases():
        matched = [f for f in findings if f.kind == expected_kind]
        ok = len(matched) > 0
        if ok:
            detected_count += 1
        results.append({"injected_kind": expected_kind, "detected": ok, "findings": [asdict(f) for f in matched]})
    clean = {"skill_id": "DoomDownSlash", "attack_power_rate": 4.2, "cooldown_sec": 6.5, "attack_num": 3, "is_basic": False}
    clean_fp = detect_skill_anomalies([clean], {"DoomDownSlash": 3}) + detect_target_anomalies({"Armor": 14000.0}, "Boss_Lv70")
    return {
        "total_injected": len(ANOMALY_KINDS),
        "total_detected": detected_count,
        "detection_rate": detected_count / float(len(ANOMALY_KINDS)),
        "clean_false_positives": len(clean_fp),
        "cases": results,
    }
