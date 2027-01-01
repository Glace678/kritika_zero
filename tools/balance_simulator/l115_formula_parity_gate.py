#!/usr/bin/env python3
# 【模块职责】量化原版、Java Zenith 与 Lua Zenith 三路径伤害公式漂移及校验和过期门禁。
# 【上游入口与下游输出】供平衡仿真与单元测试调用；只读解析数值表与源码哈希并输出结构化对账报告。
# 【线程模型与不变量】无共享可变状态，不修改任何存量 Java/Lua 脚本；无 Lua 5.1 时自动回退纯 Python 镜像。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增漂移向量须同步更新分类与回归测试，不可静默吞错或篡改存量基线。
"""L115 dual-end formula parity and attribute mismatch gate."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

from l115_formula_evaluators import (  # noqa: E402
    ActorSpec,
    AttackSpec,
    BalanceProfile,
    FormulaTables,
    VANILLA_PROFILE,
    detect_lua51_binary,
    evaluate_java_zenith,
    evaluate_lua_zenith,
    evaluate_vanilla,
    relative_error,
    zenith_power,
)

PINNED_ENGINE_HASHES = (
    "3826c1797c46eb0deecaeba128967d074c454e5514df3f5333e75230751a0c5e",
    "ddc64867c2365091e5d19ac0a011593721533efe04a7ca2abaa6a79a65ff0432",
    "4dfe5604f7c500d2f67d625b6b2984628504ce37eb602e04edf3f10595cfcd79",
)

__all__ = [
    "ActorSpec",
    "AttackSpec",
    "BalanceProfile",
    "FormulaTables",
    "PINNED_ENGINE_HASHES",
    "VANILLA_PROFILE",
    "build_drift_vectors",
    "build_reference_vectors",
    "check_damage_formula_hash",
    "detect_lua51_binary",
    "evaluate_java_zenith",
    "evaluate_lua_zenith",
    "evaluate_vanilla",
    "main",
    "relative_error",
    "run_parity_gate",
    "zenith_power",
]


def check_damage_formula_hash(server_repo: Path, verify_overlay_script: Path | None = None) -> dict[str, Any]:
    """Read-only SHA-256 check of DamageFormulaEngine.java against pinned hashes."""
    engine_path = server_repo / "server-source/src/main/java/org/jfzr/combat/DamageFormulaEngine.java"
    pinned, source = PINNED_ENGINE_HASHES, "builtin_snapshot"
    if verify_overlay_script and verify_overlay_script.is_file():
        pat = r'"combat/DamageFormulaEngine"\s*:\s*\((.*?)\)'
        m = re.search(pat, verify_overlay_script.read_text("utf-8"), re.DOTALL)
        found = tuple(re.findall(r'"([0-9a-f]{64})"', m.group(1))) if m else ()
        if found:
            pinned, source = found, str(verify_overlay_script)
    if not engine_path.is_file():
        status, current, stale = "missing_source", None, True
        scope = "verify-overlay-parity.py base_checks fails before formula comparison"
    else:
        current = hashlib.sha256(engine_path.read_bytes().replace(b"\r\n", b"\n")).hexdigest()
        stale = current not in pinned
        status = "stale" if stale else "matched"
        scope = "verify-overlay-parity.py:L49-L53 pinned hashes outdated; offline gate fails" if stale else "none"
    return {
        "category": "overlay_hash_stale", "status": status, "engine_path": str(engine_path),
        "pinned_source": source, "pinned_hashes": list(pinned), "current_sha256": current,
        "stale": stale, "impact_scope": scope,
    }


def _case(
    cid: str, cat: str, actor: ActorSpec, target: ActorSpec, attack: AttackSpec,
    spread: float = 1.0, crit: float = 1.0, **extra: Any,
) -> dict[str, Any]:
    return {
        "id": cid, "category": cat, "actor": actor, "target": target,
        "attack": attack, "spread_draw": spread, "critical_draw": crit, **extra,
    }


def build_reference_vectors() -> list[dict[str, Any]]:
    """Baseline cases where Java Zenith and Lua Zenith must match with zero drift."""
    lv70 = {
        "AttackPower": 25000.0, "DamagePlusRate": 0.2, "PenetrationRating": 6000.0,
        "CriticalRating": 2200.0, "CriticalDamageRate": 2.1, "ElementalEnchantFireLevel": 150.0,
    }
    return [
        _case(
            "baseline_lv60_noncrit", "baseline_reference",
            ActorSpec(60, True, "PLAYER", {"AttackPower": 12000.0, "CriticalRating": 500.0}),
            ActorSpec(60, False, "BOSS", {"Armor": 8000.0}), AttackSpec(power_rate=1.5), 1.0, 0.99,
        ),
        _case(
            "baseline_lv70_fire_crit_back", "baseline_reference", ActorSpec(70, True, "PLAYER", lv70),
            ActorSpec(70, False, "BOSS", {"Armor": 20000.0, "Resist_Fire": 30.0}),
            AttackSpec(power_rate=2.4, back_attack=True, elemental="Fire", posture_broken=True), 0.5, 0.05,
        ),
    ]


def build_drift_vectors() -> list[dict[str, Any]]:
    """Four targeted drift classes covering physical enchant, airborne, DamageMinusRate, and low floor."""
    lv60 = ActorSpec(60, True, "PLAYER", {"AttackPower": 10000.0})
    boss60 = ActorSpec(60, False, "BOSS", {"Armor": 5000.0})
    return [
        _case(
            "drift_physical_enchant_slash_200", "physical_enchant_ignored",
            ActorSpec(60, True, "PLAYER", {"AttackPower": 10000.0, "PhysicalEnchantSlashLevel": 200.0}),
            ActorSpec(60, False, "BOSS", {"Armor": 5000.0, "Resist_Slash": 0.0}),
            AttackSpec(power_rate=1.0, physical="Slash"), control_attack=AttackSpec(power_rate=1.0),
            impact_scope="ZenithImpact.java ignores attack.physical(); Slash 200 loses +60% multiplier",
        ),
        _case(
            "drift_airborne_not_propagated", "airborne_not_propagated", lv60, boss60,
            AttackSpec(power_rate=1.5, runtime_airborne=True),
            impact_scope="StageProjectileContact.java computes airborne but omits it from Zenith tactics",
        ),
        _case(
            "drift_damage_minus_rate_positive", "damage_minus_rate_drift", lv60,
            ActorSpec(60, False, "BOSS", {"Armor": 5000.0, "DamageMinusRate": 0.30}),
            AttackSpec(power_rate=1.5), subtype="positive_mitigation",
            impact_scope="ZenithImpact.lua omits DamageMinusRate; positive mitigation diverges from Java",
        ),
        _case(
            "drift_damage_minus_rate_negative", "damage_minus_rate_drift", lv60,
            ActorSpec(60, False, "BOSS", {"Armor": 5000.0, "DamageMinusRate": -0.25}),
            AttackSpec(power_rate=1.5), subtype="negative_vulnerability", control_target=boss60,
            impact_scope=(
                "PR #768 changed DamageFormulaEngine.adjustPlayerDamage to minusRate > 1e-10; "
                "both Vanilla and Zenith now clamp negative DamageMinusRate (-0.25) to 1.00x "
                "instead of legacy 1.25x vulnerability"
            ),
        ),
        _case(
            "drift_low_damage_floor_below_one", "low_damage_floor_drift",
            ActorSpec(1, True, "PLAYER", {"AttackPower": 10.0}), ActorSpec(1, False, "BOSS", {"Armor": 1000.0}),
            AttackSpec(power_rate=0.5, reduce=True, guard=True), spread=0.0, crit=1.0,
            impact_scope="Java Zenith clamps floor to 1 via Math.max(1L, floor); Lua returns 0",
        ),
    ]


def _ratio_drift_metrics(
    tables: FormulaTables, case: dict[str, Any], vanilla_amt: int, java_amt: int, prefix: str
) -> tuple[bool, dict[str, float]]:
    c_tgt, c_atk = case.get("control_target", case["target"]), case.get("control_attack", case["attack"])
    ctrl_v = evaluate_vanilla(tables, case["actor"], c_tgt, c_atk, case["spread_draw"], case["critical_draw"])
    ctrl_j = evaluate_java_zenith(tables, case["actor"], c_tgt, c_atk, case["critical_draw"])
    v_r, z_r = vanilla_amt / max(1, ctrl_v["amount"]), java_amt / max(1, ctrl_j["amount"])
    err = relative_error(z_r, v_r)
    return err > 1e-4, {
        f"vanilla_{prefix}_ratio": round(v_r, 6), f"zenith_{prefix}_ratio": round(z_r, 6),
        f"{prefix}_ratio_rel_error": round(err, 6),
    }


def _evaluate_cases(
    cases: list[dict[str, Any]], tables: FormulaTables, lua_bin: str | None, lua_script: Path | None
) -> list[dict[str, Any]]:
    rows = []
    for c in cases:
        v = evaluate_vanilla(tables, c["actor"], c["target"], c["attack"], c["spread_draw"], c["critical_draw"])
        j = evaluate_java_zenith(tables, c["actor"], c["target"], c["attack"], c["critical_draw"])
        l = evaluate_lua_zenith(
            tables, c["actor"], c["target"], c["attack"], c["critical_draw"], lua_bin, lua_script
        )
        j_l = relative_error(float(l["amount"]), float(j["amount"]))
        v_j = relative_error(float(j["amount"]), float(v["amount"]))
        detected, extra = j_l > 0.0, {}
        if c["category"] == "physical_enchant_ignored":
            detected, extra = _ratio_drift_metrics(tables, c, v["amount"], j["amount"], "physical")
        elif c["category"] == "damage_minus_rate_drift" and c.get("subtype") == "negative_vulnerability":
            detected, extra = _ratio_drift_metrics(tables, c, v["amount"], j["amount"], "vulnerability")
            minus_rate = c["target"].get("DamageMinusRate", 0.0)
            legacy_ratio = 1.0 - minus_rate
            suppressed = minus_rate < -1e-10 and abs(extra["vanilla_vulnerability_ratio"] - 1.0) <= 1e-4
            extra["legacy_expected_vulnerability_ratio"] = round(legacy_ratio, 6)
            extra["vanilla_negative_dmr_suppressed"] = suppressed
            detected = detected or suppressed
        rows.append({
            "id": c["id"], "category": c["category"], "subtype": c.get("subtype"), "detected": detected,
            "vanilla_amount": v["amount"], "java_zenith_amount": j["amount"], "lua_zenith_amount": l["amount"],
            "java_vs_lua_rel_error": round(j_l, 6), "vanilla_vs_java_rel_error": round(v_j, 6),
            "impact_scope": c.get("impact_scope", ""), **extra,
        })
    return rows


def _build_contract_warnings(drifts: list[dict[str, Any]]) -> list[dict[str, Any]]:
    warnings: list[dict[str, Any]] = []
    for item in drifts:
        if item.get("vanilla_negative_dmr_suppressed"):
            warnings.append({
                "code": "vanilla_negative_dmr_suppressed",
                "case_id": item["id"],
                "pr": "#768",
                "legacy_expected_ratio": item["legacy_expected_vulnerability_ratio"],
                "current_vanilla_ratio": item["vanilla_vulnerability_ratio"],
                "current_zenith_ratio": item["zenith_vulnerability_ratio"],
                "message": (
                    "PR #768 使原版负 DamageMinusRate 易伤倍率由 1.25x 变为 1.00x"
                    "（DamageFormulaEngine.adjustPlayerDamage 改为 minusRate > 1e-10）"
                ),
            })
    return warnings


def run_parity_gate(
    server_repo: Path, resource_root: Path | None = None, verify_overlay_script: Path | None = None,
    lua_script: Path | None = None, lua_binary: Path | None = None,
) -> dict[str, Any]:
    """Run all baseline checks, 4 targeted drift classes, and SHA-256 hash audit."""
    tables = FormulaTables.load(resource_root or (server_repo / "resource-minimal"))
    lua_bin = detect_lua51_binary(lua_binary)
    eff_script = lua_script if (lua_script and lua_script.is_file()) else None
    baselines = _evaluate_cases(build_reference_vectors(), tables, lua_bin, eff_script)
    drifts = _evaluate_cases(build_drift_vectors(), tables, lua_bin, eff_script)
    return {
        "gate": "l115_formula_parity_gate",
        "lua_backend": "lua5.1" if (lua_bin and eff_script) else "python_mirror",
        "baseline_max_java_lua_rel_error": max(item["java_vs_lua_rel_error"] for item in baselines),
        "baseline_results": baselines, "drift_results": drifts,
        "detected_drift_categories": sorted({item["category"] for item in drifts if item["detected"]}),
        "all_known_drifts_detected": all(item["detected"] for item in drifts),
        "contract_warnings": _build_contract_warnings(drifts),
        "hash_audit": check_damage_formula_hash(server_repo, verify_overlay_script),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-repo", type=Path, default=Path(__file__).resolve().parents[2])
    for opt in ("--resource-root", "--verify-overlay-parity", "--lua-script", "--lua-binary", "--output"):
        parser.add_argument(opt, type=Path, default=None)
    args = parser.parse_args(argv)
    report = run_parity_gate(
        server_repo=args.server_repo.resolve(),
        resource_root=args.resource_root.resolve() if args.resource_root else None,
        verify_overlay_script=args.verify_overlay_parity.resolve() if args.verify_overlay_parity else None,
        lua_script=args.lua_script.resolve() if args.lua_script else None,
        lua_binary=args.lua_binary.resolve() if args.lua_binary else None,
    )
    rendered = json.dumps(report, indent=2, ensure_ascii=False)
    if args.output:
        args.output.write_text(rendered + "\n", encoding="utf-8")
    print(rendered)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
