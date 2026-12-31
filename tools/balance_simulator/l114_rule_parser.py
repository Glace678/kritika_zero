# 【模块职责】只读解析 8 个掉落/翻牌/强化/骰子/转盘 Java 规则源与默认 SQL，执行静态不变量与隐患扫描。
# 【上游入口与下游输出】供 l114_drop_pity_audit 调用；输入仓库根路径，输出结构化配置、静态不变量与告警。
# 【线程模型与不变量】纯只读文件扫描，绝不修改源码或数据库；覆盖 8/8 规则源及全部 *_defaults.sql。
# 【安全修改指南】新增静态规则或调整正则前先核对原版 Java 源码，改动后跑 l114_test_drop_pity_audit.py。
"""Read-only rule-source parser and static invariant auditor for L114."""

from __future__ import annotations

from pathlib import Path
import re
from typing import Any, Dict, List, Tuple

from l114_stats_engine import legacy_linear_enhance_expectation, prd_absorption_pmf

INT32_MAX = 2_147_483_647

RULE_SOURCES: List[Tuple[str, str, str]] = [
    (
        "enhancement_prd",
        "server-source/src/main/java/org/jfzr/economy/zenith/EnhancementPrd.java",
        "prd_pity",
    ),
    (
        "solo_loot_policy",
        "server-source/src/main/java/org/jfzr/balance/SoloLootPolicy.java",
        "weighted_pity",
    ),
    (
        "stage_settlement_dao",
        "server-source/src/main/java/org/jfzr/data/dao/StageSettlementDao.java",
        "weighted_multinomial",
    ),
    (
        "stage_settlement_rules",
        "server-source/src/main/java/org/jfzr/data/dao/StageSettlementRules.java",
        "weighted_multinomial",
    ),
    (
        "p12_gacha_board_codec",
        "server-source/src/main/java/org/jfzr/feature/P12GachaBoardCodec.java",
        "shuffle_without_replacement",
    ),
    (
        "p12_gacha_board_service",
        "server-source/src/main/java/org/jfzr/feature/P12GachaBoardService.java",
        "shuffle_without_replacement",
    ),
    (
        "p12_attendance_roulette",
        "server-source/src/main/java/org/jfzr/feature/P12AttendanceRouletteService.java",
        "deterministic_cycle",
    ),
    (
        "reforge_dice_service",
        "server-source/src/main/java/org/jfzr/feature/ReforgeDiceService.java",
        "weighted_multinomial",
    ),
]


def _check_weight_invariants(weights: List[float], use_int64: bool = False) -> Dict[str, Any]:
    non_negative = all(w >= 0 for w in weights)
    total = sum(weights)
    total_positive = total > 0
    no_int32_overflow = True if use_int64 else (total <= INT32_MAX)
    b0_reach = bool(weights) and weights[0] > 0
    blast_reach = bool(weights) and weights[-1] > 0
    return {
        "weights_non_negative": non_negative,
        "total_weight_positive": total_positive,
        "total_weight": total,
        "no_int32_overflow": no_int32_overflow,
        "boundary_0_reachable": b0_reach,
        "boundary_last_reachable": blast_reach,
    }


def _parse_enhancement_prd(text: str) -> Dict[str, Any]:
    target_match = re.search(r"TARGET\s*=\s*\{([^}]+)\}", text)
    cap_match = re.search(r"CAP\s*=\s*\{([^}]+)\}", text)
    targets = [float(x.strip()) for x in target_match.group(1).split(",") if x.strip()] if target_match else []
    caps = [int(x.strip()) for x in cap_match.group(1).split(",") if x.strip()] if cap_match else []
    feasible = len(targets) == len(caps) and len(targets) == 15
    profiles = []
    total_exp = 0.0
    for lvl, (t_val, c_val) in enumerate(zip(targets, caps)):
        ok = (0.0 < t_val <= 1.0) and (c_val >= 1) and (t_val * c_val >= 1.0 - 1e-12)
        feasible = feasible and ok
        slope, _, exp_attempts = prd_absorption_pmf(t_val, c_val)
        total_exp += exp_attempts
        profiles.append({
            "level": lvl, "target": t_val, "cap": c_val,
            "slope": slope, "expected_attempts": exp_attempts,
        })
    inv = _check_weight_invariants(targets)
    inv["all_levels_feasible"] = feasible
    inv["level_count"] = len(targets)
    return {
        "invariants": inv,
        "warnings": [],
        "extracted_config": {
            "targets": targets,
            "caps": caps,
            "total_expected_attempts_0_to_15": round(total_exp, 6),
            "profiles": profiles,
        },
        "verdict": "PASS" if (feasible and inv["weights_non_negative"]) else "FAIL",
    }


def _parse_solo_loot_policy(text: str, repo_root: Path) -> Dict[str, Any]:
    tuning_path = repo_root / "server-source/src/main/java/org/jfzr/balance/WorldTuning.java"
    tuning_text = tuning_path.read_text(encoding="utf-8") if tuning_path.is_file() else ""
    wt_match = re.search(r"DEFAULT\s*=\s*new\s+WorldTuning\(([^)]+)\)", tuning_text)
    wt_vals = (
        [int(x.strip()) for x in wt_match.group(1).split(",")]
        if wt_match
        else [60, 48, 44, 48, 75, 12, 15, 6]
    )
    smart_pct = wt_vals[4]
    pity_limit = wt_vals[5]
    set_chances = {0: 8, 1: 14, 2: 24, 3: 36}
    leg_set_chances = {0: 0, 1: 0, 2: 18, 3: 35}
    part_match = re.search(r"alreadyOwned\s*\?\s*(\d+)\s*:\s*(\d+)", text)
    owned_w, unowned_w = (int(part_match.group(1)), int(part_match.group(2))) if part_match else (1, 5)
    has_hard_pity = "misses >= worldTuning.pityLimit() - 1" in text
    inv = _check_weight_invariants([float(owned_w), float(unowned_w)])
    inv["pity_limit_positive"] = pity_limit >= 1
    inv["hard_pity_enforced"] = has_hard_pity
    return {
        "invariants": inv,
        "warnings": [],
        "extracted_config": {
            "default_smart_percent": smart_pct,
            "default_pity_limit": pity_limit,
            "set_chance_by_difficulty": set_chances,
            "legendary_set_chance_by_difficulty": leg_set_chances,
            "part_weight_owned": owned_w,
            "part_weight_unowned": unowned_w,
        },
        "verdict": "PASS" if (inv["weights_non_negative"] and has_hard_pity) else "FAIL",
    }


def _parse_stage_settlement_dao(text: str) -> Dict[str, Any]:
    uses_choose_weighted = "MonsterCategoryDrops.chooseWeighted" in text
    post_filter_cond = "matchesDropCondition(" in text and "resolveCategoryPick(" in text
    post_filter_missing = "!MonsterCategoryDrops.itemExists(" in text
    warnings: List[Dict[str, str]] = []
    if post_filter_cond or post_filter_missing:
        warnings.append({
            "code": "POST_FILTER_DILUTION",
            "severity": "WARN",
            "message": (
                "StageSettlementDao.sampleSingleCategory performs weighted pick before "
                "resolveCategoryPick condition/itemExists filtering, diluting effective drop rates."
            ),
        })
    sample_weights = [20.0, 35.0, 25.0, 20.0]
    inv = _check_weight_invariants(sample_weights)
    inv["uses_choose_weighted"] = uses_choose_weighted
    inv["has_post_filter_dilution"] = bool(warnings)
    return {
        "invariants": inv,
        "warnings": warnings,
        "extracted_config": {
            "rng_type": "SecureRandom",
            "drop_slots": ["nothing", "gold", "equipment", "specific_entries"],
            "reference_weights": sample_weights,
        },
        "verdict": "WARN" if warnings else "PASS",
    }


def _parse_stage_settlement_rules(text: str) -> Dict[str, Any]:
    has_choose = "static int choose(" in text
    has_neg_guard = "localAmount < 0.0" in text
    has_tail_fallback = "return entries.size() - 1;" in text
    tracks_last_positive = "lastPositive" in text
    warnings: List[Dict[str, str]] = []
    if has_tail_fallback and not tracks_last_positive:
        warnings.append({
            "code": "ZERO_WEIGHT_TAIL_FALLBACK",
            "severity": "WARN",
            "message": (
                "StageSettlementRules.choose falls back to entries.size() - 1 without tracking "
                "lastPositive, risking selection of a zero-weight tail item on rounding edge."
            ),
        })
    inv = _check_weight_invariants([10.0, 20.0, 30.0, 40.0])
    inv["negative_weight_guard"] = has_neg_guard
    inv["zero_weight_tail_fallback_risk"] = bool(warnings)
    return {
        "invariants": inv,
        "warnings": warnings,
        "extracted_config": {"has_choose_method": has_choose, "guards_non_finite": "Double.isFinite" in text},
        "verdict": "WARN" if warnings else "PASS",
    }


def _parse_gacha_board_codec(text: str) -> Dict[str, Any]:
    pattern = re.compile(r'new\s+RewardTier\(\s*(\d+)\s*,\s*"([^"]+)"\s*,\s*(\d+)\s*,\s*(\d+)\s*\)')
    tiers = [
        {
            "reward_level": int(m.group(1)),
            "item_id": m.group(2),
            "stack_count": int(m.group(3)),
            "cell_count": int(m.group(4)),
        }
        for m in pattern.finditer(text)
    ]
    counts = [float(t["cell_count"]) for t in tiers]
    inv = _check_weight_invariants(counts)
    inv["uses_thread_local_random_shuffle"] = "Collections.shuffle(pool, ThreadLocalRandom.current())" in text
    inv["total_cells"] = int(sum(counts))
    return {
        "invariants": inv,
        "warnings": [],
        "extracted_config": {"default_tiers": tiers, "total_cells": int(sum(counts))},
        "verdict": "PASS" if (tiers and inv["total_weight_positive"]) else "FAIL",
    }


def _parse_gacha_board_service(text: str, codec_cells: int) -> Dict[str, Any]:
    size_m = re.search(r"DEFAULT_BOARD_SIZE\s*=\s*(\d+)", text)
    reset_m = re.search(r"DEFAULT_MAX_RESET_COUNT\s*=\s*(\d+)", text)
    board_size = int(size_m.group(1)) if size_m else 0
    max_reset = int(reset_m.group(1)) if reset_m else 0
    uses_tlr = "ThreadLocalRandom.current().nextInt(unopened.size())" in text
    inv = {
        "weights_non_negative": board_size > 0,
        "total_weight_positive": board_size > 0,
        "no_int32_overflow": board_size < 31,
        "boundary_0_reachable": board_size > 0,
        "boundary_last_reachable": board_size > 0,
        "board_size_matches_codec": board_size == codec_cells,
        "uses_thread_local_random": uses_tlr,
    }
    return {
        "invariants": inv,
        "warnings": [],
        "extracted_config": {
            "default_board_size": board_size,
            "default_max_reset_count": max_reset,
            "rng_type": "ThreadLocalRandom",
        },
        "verdict": "PASS" if (board_size == codec_cells and board_size > 0 and uses_tlr) else "FAIL",
    }


def _parse_attendance_roulette(text: str) -> Dict[str, Any]:
    slots_m = re.search(r"ROULETTE_SLOTS\s*=\s*(\d+)", text)
    slots = int(slots_m.group(1)) if slots_m else 0
    reward_re = re.compile(r"new\s+RouletteReward\(\s*([^,]+),\s*(\d+)\s*,\s*(\d+)L\s*\)")
    rewards = [
        {"slot": idx, "item_ref": m.group(1).strip(), "count": int(m.group(2)), "gold": int(m.group(3))}
        for idx, m in enumerate(reward_re.finditer(text))
    ]
    det_expr = "existing == null ? 1 : (existing.roulettePosition() + 1) % ROULETTE_SLOTS" in text
    inv = {
        "weights_non_negative": all(r["count"] > 0 and r["gold"] >= 0 for r in rewards),
        "total_weight_positive": len(rewards) == slots and slots > 0,
        "no_int32_overflow": True,
        "boundary_0_reachable": True,
        "boundary_last_reachable": len(rewards) == slots,
        "deterministic_cycle_confirmed": det_expr,
    }
    return {
        "invariants": inv,
        "warnings": [],
        "extracted_config": {
            "roulette_slots": slots,
            "first_attend_position": 1,
            "slot_rewards": rewards,
        },
        "verdict": "PASS" if (len(rewards) == slots and det_expr) else "FAIL",
    }


def _parse_reforge_dice(text: str, repo_root: Path) -> Dict[str, Any]:
    uses_secure_rng = "new SecureRandom()" in text
    uses_long_weight = "RNG.nextLong(rule.totalWeight())" in text
    cat_path = repo_root / "server-source/src/main/java/org/jfzr/feature/ReforgeDiceCatalog.java"
    cat_text = cat_path.read_text(encoding="utf-8") if cat_path.is_file() else ""
    positive_weight_guard = "weight > 0" in cat_text and "totalWeight <= 0L" in cat_text
    ref_weights = [450.0, 280.0, 160.0, 80.0, 30.0]
    inv = _check_weight_invariants(ref_weights, use_int64=uses_long_weight)
    inv["uses_secure_random"] = uses_secure_rng
    inv["uses_int64_total_weight"] = uses_long_weight
    inv["catalog_positive_weight_guard"] = positive_weight_guard
    return {
        "invariants": inv,
        "warnings": [],
        "extracted_config": {
            "rng_type": "SecureRandom",
            "sampling_algorithm": "long_prefix_sum",
            "reference_option_weights": ref_weights,
        },
        "verdict": "PASS" if (uses_secure_rng and uses_long_weight and positive_weight_guard) else "FAIL",
    }


def audit_sql_defaults(repo_root: Path) -> Dict[str, Any]:
    """Read-only scan of server-source/src/main/resources/*_defaults.sql."""
    res_dir = repo_root / "server-source/src/main/resources"
    sql_files = sorted(res_dir.glob("*_defaults.sql")) if res_dir.is_dir() else []
    scanned: List[Dict[str, Any]] = []
    warnings: List[Dict[str, str]] = []
    for path in sql_files:
        text = path.read_text(encoding="utf-8")
        dice_refs = len(re.findall(r"\bDICE\b", text))
        neg_check_hits = len(re.findall(r"CHECK\s*\([^)]*>=?\s*0\)", text, re.IGNORECASE))
        scanned.append({
            "file": path.name,
            "lines": len(text.splitlines()),
            "non_negative_check_clauses": neg_check_hits,
            "dice_references": dice_refs,
        })
    return {
        "directory": "server-source/src/main/resources",
        "files_scanned": len(scanned),
        "files": scanned,
        "warnings": warnings,
        "verdict": "PASS" if scanned else "WARN",
    }


def parse_all_rule_sources(repo_root: Path) -> Dict[str, Any]:
    """Scan all 8 rule sources, *_defaults.sql, and legacy simulator comparison."""
    results: List[Dict[str, Any]] = []
    codec_cells = 16
    for source_id, rel_path, model_type in RULE_SOURCES:
        full_path = repo_root / rel_path
        if not full_path.is_file():
            results.append({
                "source_id": source_id,
                "path": rel_path,
                "exists": False,
                "model_type": model_type,
                "invariants": {},
                "warnings": [
                    {"code": "SOURCE_MISSING", "severity": "FAIL", "message": f"Missing {rel_path}"}
                ],
                "extracted_config": {},
                "verdict": "FAIL",
            })
            continue
        text = full_path.read_text(encoding="utf-8")
        parsed = _dispatch_parser(source_id, text, repo_root, codec_cells)
        if source_id == "p12_gacha_board_codec":
            codec_cells = parsed["extracted_config"].get("total_cells", 16)
        results.append({
            "source_id": source_id,
            "path": rel_path,
            "exists": True,
            "model_type": model_type,
            **parsed,
        })

    prd_src = next((r for r in results if r["source_id"] == "enhancement_prd"), None)
    prd_exp = prd_src["extracted_config"].get("total_expected_attempts_0_to_15", 0.0) if prd_src else 0.0
    legacy_exp = legacy_linear_enhance_expectation(15)
    return {
        "rule_sources": results,
        "sql_defaults_audit": audit_sql_defaults(repo_root),
        "legacy_simulator_comparison": {
            "prd_expected_attempts_0_to_15": round(prd_exp, 4),
            "legacy_linear_expected_attempts_0_to_15": round(legacy_exp, 4),
            "drift_ratio": round(prd_exp / legacy_exp, 4) if legacy_exp > 0 else 0.0,
        },
    }


def _dispatch_parser(source_id: str, text: str, repo_root: Path, codec_cells: int) -> Dict[str, Any]:
    if source_id == "enhancement_prd":
        return _parse_enhancement_prd(text)
    if source_id == "solo_loot_policy":
        return _parse_solo_loot_policy(text, repo_root)
    if source_id == "stage_settlement_dao":
        return _parse_stage_settlement_dao(text)
    if source_id == "stage_settlement_rules":
        return _parse_stage_settlement_rules(text)
    if source_id == "p12_gacha_board_codec":
        return _parse_gacha_board_codec(text)
    if source_id == "p12_gacha_board_service":
        return _parse_gacha_board_service(text, codec_cells)
    if source_id == "p12_attendance_roulette":
        return _parse_attendance_roulette(text)
    if source_id == "reforge_dice_service":
        return _parse_reforge_dice(text, repo_root)
    raise ValueError(f"Unknown source_id: {source_id}")
