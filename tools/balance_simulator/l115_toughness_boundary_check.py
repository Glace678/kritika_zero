# 【模块职责】L115 仿真器破霸体四项边界契约审计与实时 XML 批量校验入口。
# 【上游入口与下游输出】接收 NPC 数值字典或 XML 与命中序列，输出结构化 BoundaryIssue/AuditReport。
# 【线程模型与不变量】无全局可变状态，纯函数审计并依赖 l115_toughness_model 对齐服务端状态机。
# 【安全修改指南（供人类与轻量 AI 阅读）】改动审计规则后运行 pytest tools/balance_simulator/test_l115_toughness_boundary_check.py。

from __future__ import annotations

import argparse
from dataclasses import dataclass, field
import json
import math
from pathlib import Path
from typing import Any, Mapping, Sequence
import xml.etree.ElementTree as ET

try:
    from .l115_toughness_model import (
        BASIC_MIN_INTERVAL_NANOS,
        INT64_MAX,
        INT64_MIN,
        MAX_TG_DURATION_SEC,
        FeedbackTuning,
        HitFeedbackValidatorModel,
        HitType,
        ToughnessEngineModel,
        ToughnessHit,
        ToughnessPolicy,
        ToughnessSnapshot,
        attribute_rate,
        fallback_loss,
        i64_add,
        i64_sub,
        native_loss,
        parse_catalog_number,
        to_i64,
        type_factor,
    )
except ImportError:
    from l115_toughness_model import (  # type: ignore[no-redef]
        BASIC_MIN_INTERVAL_NANOS,
        INT64_MAX,
        INT64_MIN,
        MAX_TG_DURATION_SEC,
        FeedbackTuning,
        HitFeedbackValidatorModel,
        HitType,
        ToughnessEngineModel,
        ToughnessHit,
        ToughnessPolicy,
        ToughnessSnapshot,
        attribute_rate,
        fallback_loss,
        i64_add,
        i64_sub,
        native_loss,
        parse_catalog_number,
        to_i64,
        type_factor,
    )

NUMERIC_STATUS_KEYS = (
    "MaxToughnessGauge",
    "TG_Off_ResetTime",
    "TG_UnhitableTime",
    "TG_SetArmor",
    "TG_SetIgnoreLessDmg",
    "TG_SetMaxDmg",
    "TG_SuperArmorCrashRate",
)
RATE_PREFIXES = ("TG_ElementalDmgRate_", "TG_PhysicalDmgRate_")

__all__ = [
    "AuditReport",
    "BASIC_MIN_INTERVAL_NANOS",
    "BoundaryIssue",
    "FeedbackTuning",
    "HitFeedbackValidatorModel",
    "HitType",
    "INT64_MAX",
    "INT64_MIN",
    "MAX_TG_DURATION_SEC",
    "ToughnessEngineModel",
    "ToughnessHit",
    "ToughnessPolicy",
    "ToughnessSnapshot",
    "attribute_rate",
    "audit_back_attack_basic_dedup",
    "audit_negative_rate_inversion",
    "audit_non_finite_injection",
    "audit_spawn_reset_duration",
    "audit_xml_file",
    "fallback_loss",
    "i64_add",
    "i64_sub",
    "load_npc_statuses_from_xml",
    "native_loss",
    "parse_catalog_number",
    "run_boundary_audit",
    "to_i64",
    "type_factor",
]


@dataclass(frozen=True)
class BoundaryIssue:
    code: str
    severity: str
    field: str
    message: str
    details: dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True)
class AuditReport:
    ok: bool
    issues: list[BoundaryIssue]
    metrics: dict[str, Any] = field(default_factory=dict)


def _is_numeric_status_key(key: str) -> bool:
    if key in NUMERIC_STATUS_KEYS or key.startswith(RATE_PREFIXES):
        return True
    return key.startswith("Difficult_") and (
        key.endswith("_Tg_MaxGaugeRate") or key.endswith("_TgOff_ResetTimeRate")
    )


def _safe_float(raw: str | None, fallback: float) -> float | None:
    if raw is None or not raw.strip():
        return fallback
    try:
        val = float(raw)
    except ValueError:
        return None
    return val if math.isfinite(val) else None


def _safe_attr_rate(values: Mapping[str, str], prefix: str, names: str | None) -> float | None:
    try:
        return attribute_rate(values, prefix, names)
    except ValueError:
        return None


def _probe_hit_for_rate_key(key: str) -> ToughnessHit:
    if key.startswith("TG_ElementalDmgRate_"):
        return ToughnessHit(1, 0, 1.0, 100.0, element=key[len("TG_ElementalDmgRate_") :])
    return ToughnessHit(1, 0, 1.0, 100.0, physical=key[len("TG_PhysicalDmgRate_") :])


def audit_non_finite_injection(
    values: Mapping[str, str],
    hits: Sequence[ToughnessHit] = (),
    policy: ToughnessPolicy | None = None,
) -> list[BoundaryIssue]:
    """边界审计 1：检出配置字段、命中参数或扣韧结果中的 NaN/Inf 注入。"""
    issues: list[BoundaryIssue] = []
    active_policy = policy or ToughnessPolicy()
    for key, raw in values.items():
        if not _is_numeric_status_key(key) or not raw.strip():
            continue
        if _safe_float(raw, 0.0) is None:
            issues.append(
                BoundaryIssue("TOUGHNESS_NON_FINITE", "ERROR", key, f"检测到非有限或非法数值配置 {key}={raw!r}")
            )
    for idx, hit in enumerate(hits):
        if not (math.isfinite(hit.skill_rate) and math.isfinite(hit.applied_damage)):
            issues.append(
                BoundaryIssue("TOUGHNESS_NON_FINITE", "ERROR", f"hits[{idx}]", "命中 skill_rate 或 applied_damage 为 NaN/Inf")
            )
            continue
        if issues:
            continue
        raw_amount = (
            hit.skill_rate
            * 100.0
            * attribute_rate(values, "TG_ElementalDmgRate_", hit.element)
            * attribute_rate(values, "TG_PhysicalDmgRate_", hit.physical)
        )
        n_loss = native_loss(values, hit)
        f_loss = fallback_loss(active_policy.feedback, hit)
        if not (math.isfinite(raw_amount) and math.isfinite(n_loss) and math.isfinite(f_loss)):
            issues.append(
                BoundaryIssue("TOUGHNESS_NON_FINITE", "ERROR", f"hits[{idx}]", "扣韧计算溢出为 NaN/Inf")
            )
    return issues


def audit_negative_rate_inversion(
    values: Mapping[str, str],
    hits: Sequence[ToughnessHit] = (),
) -> list[BoundaryIssue]:
    """边界审计 2：检出负元素/物理/破防倍率，并在 TG_SetArmor > 0 时标注旧版护甲反演风险（服务端已早退防护）。"""
    armor = _safe_float(values.get("TG_SetArmor"), 0.0)
    armor_val = 0.0 if armor is None else armor
    issues = _audit_negative_rate_keys(values, armor_val)
    issues.extend(_audit_negative_hit_inversions(values, hits, armor_val))
    return issues


def _audit_negative_rate_keys(values: Mapping[str, str], armor: float) -> list[BoundaryIssue]:
    issues: list[BoundaryIssue] = []
    for key, raw in values.items():
        if not (key.startswith(RATE_PREFIXES) or key == "TG_SuperArmorCrashRate"):
            continue
        val = _safe_float(raw, 1.0)
        if val is None or val >= 0.0:
            continue
        issues.append(
            BoundaryIssue("NEGATIVE_RATE_CONFIG", "ERROR", key, f"检测到负破韧倍率 {key}={val}", {"value": val})
        )
        if armor > 0.0 and key.startswith(RATE_PREFIXES):
            loss = native_loss(values, _probe_hit_for_rate_key(key))
            guarded = loss <= 0.0
            severity = "WARNING" if guarded else "ERROR"
            msg = (
                f"负倍率 {key}={val} 搭配护甲 TG_SetArmor={armor} 存在旧版护甲反演风险（服务端已早退防护，当前扣韧={loss}）"
                if guarded
                else f"负倍率 {key}={val} 经护甲 TG_SetArmor={armor} 反转为正向扣韧 +{loss}"
            )
            issues.append(
                BoundaryIssue(
                    "NEGATIVE_RATE_ARMOR_INVERSION",
                    severity,
                    key,
                    msg,
                    {
                        "rate": val,
                        "armor": armor,
                        "actual_loss": loss,
                        "legacy_inverted_loss": 0.1,
                        "server_guarded": guarded,
                    },
                )
            )
    return issues


def _audit_negative_hit_inversions(
    values: Mapping[str, str], hits: Sequence[ToughnessHit], armor: float
) -> list[BoundaryIssue]:
    if armor <= 0.0:
        return []
    issues: list[BoundaryIssue] = []
    for idx, hit in enumerate(hits):
        if not math.isfinite(hit.skill_rate) or hit.skill_rate <= 0.0:
            continue
        e_rate = _safe_attr_rate(values, "TG_ElementalDmgRate_", hit.element)
        p_rate = _safe_attr_rate(values, "TG_PhysicalDmgRate_", hit.physical)
        if e_rate is None or p_rate is None or (e_rate * p_rate) >= 0.0:
            continue
        loss = native_loss(values, hit)
        guarded = loss <= 0.0
        severity = "WARNING" if guarded else "ERROR"
        msg = (
            f"命中向量含负倍率且 TG_SetArmor={armor} > 0，存在旧版护甲反演风险（服务端已早退防护，当前扣韧={loss}）"
            if guarded
            else f"命中向量触发负倍率护甲保底反转为 +{loss}"
        )
        issues.append(
            BoundaryIssue(
                "NEGATIVE_RATE_ARMOR_INVERSION",
                severity,
                f"hits[{idx}]",
                msg,
                {
                    "element_rate": e_rate,
                    "physical_rate": p_rate,
                    "actual_loss": loss,
                    "legacy_inverted_loss": 0.1,
                    "server_guarded": guarded,
                },
            )
        )
    return issues


def audit_spawn_reset_duration(
    values: Mapping[str, str],
    difficulty: str = "NORMAL",
    policy: ToughnessPolicy | None = None,
) -> list[BoundaryIssue]:
    """边界审计 3：刷怪期预检难度缩放后 TG_Off_ResetTime ∈ (0, 120] 与 TG_UnhitableTime ∈ [0, 120]。"""
    issues: list[BoundaryIssue] = []
    active_policy = policy or ToughnessPolicy()
    base_reset = _safe_float(values.get("TG_Off_ResetTime"), active_policy.fallback_break_nanos / 1e9)
    diff_rate = _safe_float(values.get(f"Difficult_{difficulty}_TgOff_ResetTimeRate"), 1.0)
    if base_reset is None or diff_rate is None:
        issues.append(
            BoundaryIssue("RESET_DURATION_OUT_OF_RANGE", "ERROR", "TG_Off_ResetTime", "重置时长或难度倍率为非有限值")
        )
    else:
        scaled = base_reset * diff_rate
        if not math.isfinite(scaled) or scaled <= 0.0 or scaled > MAX_TG_DURATION_SEC:
            issues.append(
                BoundaryIssue(
                    "RESET_DURATION_OUT_OF_RANGE",
                    "ERROR",
                    "TG_Off_ResetTime",
                    f"难度 {difficulty} 缩放后重置时长 {scaled}s 越出 (0, 120]",
                    {"difficulty": difficulty, "base_reset": base_reset, "rate": diff_rate, "scaled_reset": scaled},
                )
            )
    immunity = _safe_float(values.get("TG_UnhitableTime"), active_policy.immunity_nanos / 1e9)
    if immunity is None or immunity < 0.0 or immunity > MAX_TG_DURATION_SEC:
        issues.append(
            BoundaryIssue(
                "RESET_DURATION_OUT_OF_RANGE",
                "ERROR",
                "TG_UnhitableTime",
                f"破防恢复免疫时长 {immunity}s 越出 [0, 120]",
                {"immunity": immunity},
            )
        )
    return issues


def audit_back_attack_basic_dedup(
    values: Mapping[str, str],
    hit_events: Sequence[tuple[int, ToughnessHit]],
    policy: ToughnessPolicy | None = None,
    maximum: float = 10_000.0,
    native_gauge: bool = True,
) -> list[BoundaryIssue]:
    """边界审计 4：对比服务端先占位与延迟占位，检出背击忽略或零扣韧普攻误耗 100ms 去重窗。"""
    active_policy = policy or ToughnessPolicy()
    actual_engine = ToughnessEngineModel(active_policy, defer_claim_until_valid=False)
    ideal_engine = ToughnessEngineModel(active_policy, defer_claim_until_valid=True)
    actual_engine.add(1, maximum, native_gauge, values, 0)
    ideal_engine.add(1, maximum, native_gauge, values, 0)
    issues: list[BoundaryIssue] = []
    last_ignored_ts: int | None = None
    for idx, (ts, hit) in enumerate(hit_events):
        actual_ok = actual_engine.hit(1, hit, ts)
        ideal_ok = ideal_engine.hit(1, hit, ts)
        if hit.issued_as_basic and not actual_ok and not ideal_ok and _is_ignored_basic(values, hit, native_gauge, active_policy):
            last_ignored_ts = to_i64(ts)
        elif hit.issued_as_basic and not actual_ok and ideal_ok:
            gap_ms = None if last_ignored_ts is None else i64_sub(to_i64(ts), last_ignored_ts) / 1e6
            issues.append(
                BoundaryIssue(
                    "BACK_ATK_CONSUMES_BASIC_WINDOW",
                    "ERROR",
                    f"hit_events[{idx}]",
                    f"合法普攻因前置忽略背击/零扣韧普攻提前占满 100ms 去重窗而被误拒 (间隔={gap_ms}ms)",
                    {"timestamp_nanos": ts, "gap_ms": gap_ms},
                )
            )
    return issues


def _is_ignored_basic(
    values: Mapping[str, str], hit: ToughnessHit, native_gauge: bool, policy: ToughnessPolicy
) -> bool:
    if hit.server_back_attack and values.get("TG_IgnoreBackAtkDmg", "").lower() == "true":
        return True
    loss = native_loss(values, hit) if native_gauge else fallback_loss(policy.feedback, hit)
    return not math.isfinite(loss) or loss <= 0.0


def load_npc_statuses_from_xml(xml_path: str | Path) -> dict[str, dict[str, str]]:
    """可选实时 XML 解析：对齐 ToughnessCatalog.readStatuses 提取 Npc/NamedNpc 的 DefaultStatus。"""
    root = ET.parse(xml_path).getroot()
    definitions: dict[str, dict[str, str]] = {}
    for item in root.iter("item"):
        item_type = item.attrib.get("type", "")
        if not (item_type.endswith("::Npc") or item_type.endswith("::NamedNpc")):
            continue
        npc_id = _xml_child_val(item, "Id")
        if npc_id:
            definitions[npc_id] = _parse_default_status(item)
    return definitions


def _parse_default_status(item: ET.Element) -> dict[str, str]:
    status_node = item.find("DefaultStatus")
    if status_node is None:
        return {}
    statuses: dict[str, str] = {}
    for pair in status_node.findall("item"):
        key = _xml_child_val(pair, "key")
        if key.strip():
            statuses[key] = _xml_child_val(pair, "value")
    return statuses


def _xml_child_val(element: ET.Element, tag: str) -> str:
    child = element.find(tag)
    return "" if child is None else child.attrib.get("value", "")


def run_boundary_audit(
    values: Mapping[str, str],
    *,
    difficulty: str = "NORMAL",
    hits: Sequence[ToughnessHit] = (),
    timed_hits: Sequence[tuple[int, ToughnessHit]] = (),
    policy: ToughnessPolicy | None = None,
    maximum: float = 10_000.0,
    native_gauge: bool = True,
) -> AuditReport:
    """执行全部四项破霸体边界审计并汇总报告。"""
    active_policy = policy or ToughnessPolicy()
    all_hits = list(hits) + [hit for _, hit in timed_hits]
    issues: list[BoundaryIssue] = []
    issues.extend(audit_non_finite_injection(values, all_hits, active_policy))
    if not any(item.code == "TOUGHNESS_NON_FINITE" for item in issues):
        issues.extend(audit_negative_rate_inversion(values, all_hits))
    issues.extend(audit_spawn_reset_duration(values, difficulty, active_policy))
    can_sim = not any(
        item.code in ("TOUGHNESS_NON_FINITE", "RESET_DURATION_OUT_OF_RANGE") for item in issues
    )
    if timed_hits and can_sim:
        issues.extend(
            audit_back_attack_basic_dedup(values, timed_hits, active_policy, maximum, native_gauge)
        )
    return AuditReport(ok=len(issues) == 0, issues=issues, metrics={"issue_count": len(issues)})


def audit_xml_file(xml_path: str | Path, difficulty: str = "NORMAL") -> dict[str, AuditReport]:
    """对实时 NPC XML 中的所有 Npc/NamedNpc 条目批量运行破霸体边界审计。"""
    statuses_by_npc = load_npc_statuses_from_xml(xml_path)
    return {
        npc_id: run_boundary_audit(values, difficulty=difficulty)
        for npc_id, values in statuses_by_npc.items()
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L115 破霸体边界契约检验工具")
    parser.add_argument("--xml", required=True, help="NPC XML 文件路径")
    parser.add_argument("--difficulty", default="NORMAL", help="难度名称，默认 NORMAL")
    args = parser.parse_args(argv)
    reports = audit_xml_file(args.xml, difficulty=args.difficulty)
    summary = {
        npc_id: {
            "ok": rep.ok,
            "issues": [{"code": i.code, "field": i.field, "message": i.message} for i in rep.issues],
        }
        for npc_id, rep in reports.items()
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0 if all(rep.ok for rep in reports.values()) else 1


if __name__ == "__main__":
    raise SystemExit(main())
