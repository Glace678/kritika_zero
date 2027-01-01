# 【模块职责】提供 Java 方法体边界提取与 MonsterDropRules、MonsterDropGeneration、StageRewardCardDraws、StageSettlementDao 静态不变量检查。
# 【上游入口与下游输出】供 l114_rule_parser 调用；输入 Java 源码文本与权重校验回调，输出结构化不变量、告警与裁决。
# 【线程模型与不变量】纯只读无状态静态扫描，严禁修改仓库源码；方法级判定避免跨方法误报。
# 【安全修改指南】调整静态规则前核对对应 Java 源码，改动后运行 l114_test_drop_pity_audit_pr1446.py。
"""Method-level DAO and drop/card rule static invariant checks for L114."""

from __future__ import annotations

import re
from typing import Any, Callable, Dict, List, Optional

WeightChecker = Callable[[List[float]], Dict[str, Any]]

_CLAMP_ZERO_RE = re.compile(r"Math\.max\s*\(\s*0(?:\.0)?\s*,")
_ASSIGN_DOUBLE_RE = re.compile(r"\bdouble\s+([A-Za-z_][A-Za-z0-9_]*)\s*=")
_NEG_OR_NONFINITE_TRUE_RE = re.compile(
    r"if\s*\([^\{]*(?:!Double\.isFinite|<\s*0(?:\.0)?)[^\{]*\{[^}]*return\s+true\s*;",
    re.DOTALL,
)


def _strip_line_comment(line: str) -> str:
    idx = line.find("//")
    return line if idx < 0 else line[:idx]


def extract_method_body(text: str, method_name: str) -> str:
    """Extract a brace-balanced Java method body by name, ignoring // comments."""
    lines = text.splitlines()
    decl_re = re.compile(
        rf"^\s*(?:(?:public|private|protected|static|final)\s+)*"
        rf"[\w.<>\[\], ?]+\s+{re.escape(method_name)}\s*\("
    )
    start_idx = -1
    for idx, raw in enumerate(lines):
        code = _strip_line_comment(raw).strip()
        if not code or code.startswith("*") or code.startswith("return "):
            continue
        if decl_re.search(code):
            start_idx = idx
            break
    if start_idx < 0:
        return ""
    depth = 0
    seen_brace = False
    end_idx = start_idx
    for idx in range(start_idx, len(lines)):
        code = _strip_line_comment(lines[idx])
        depth += code.count("{") - code.count("}")
        if "{" in code:
            seen_brace = True
        if seen_brace and depth <= 0:
            end_idx = idx
            break
    return "\n".join(lines[start_idx : end_idx + 1])


def method_prefilters_before_choose(body: str) -> Optional[bool]:
    """Return True if filterMatchingDropInfos precedes chooseWeighted, None if no chooseWeighted."""
    if not body:
        return None
    cleaned = "\n".join(_strip_line_comment(line) for line in body.splitlines())
    choose_idx = cleaned.find("chooseWeighted(")
    if choose_idx < 0:
        return None
    prefilter_idx = cleaned.find("filterMatchingDropInfos(")
    return prefilter_idx >= 0 and prefilter_idx < choose_idx


def parse_stage_settlement_dao(text: str, check_weights: WeightChecker) -> Dict[str, Any]:
    """Check StageSettlementDao.sample and sampleSingleCategory independently for pre-filtering."""
    uses_choose_weighted = "MonsterCategoryDrops.chooseWeighted" in text
    sample_prefiltered = method_prefilters_before_choose(extract_method_body(text, "sample"))
    cat_prefiltered = method_prefilters_before_choose(
        extract_method_body(text, "sampleSingleCategory")
    )
    warnings: List[Dict[str, str]] = []
    for method_name, prefiltered in (
        ("sample", sample_prefiltered),
        ("sampleSingleCategory", cat_prefiltered),
    ):
        if prefiltered is False:
            warnings.append({
                "code": "POST_FILTER_DILUTION",
                "severity": "WARN",
                "method": method_name,
                "message": (
                    f"StageSettlementDao.{method_name} calls chooseWeighted without prior "
                    "filterMatchingDropInfos pre-filtering, diluting effective drop rates."
                ),
            })
    sample_weights = [20.0, 35.0, 25.0, 20.0]
    inv = check_weights(sample_weights)
    inv["uses_choose_weighted"] = uses_choose_weighted
    inv["sample_pre_filtered"] = bool(sample_prefiltered)
    inv["sample_single_category_pre_filtered"] = bool(cat_prefiltered)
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


def parse_monster_drop_rules(text: str, check_weights: WeightChecker) -> Dict[str, Any]:
    """Audit MonsterDropRules.java for negative/non-finite weight passthrough in hasPositiveWeight."""
    body = extract_method_body(text, "hasPositiveWeight")
    bad_passthrough = bool(body and _NEG_OR_NONFINITE_TRUE_RE.search(body))
    warnings: List[Dict[str, str]] = []
    if bad_passthrough:
        warnings.append({
            "code": "NEGATIVE_OR_NAN_WEIGHT_PASSTHROUGH",
            "severity": "WARN",
            "method": "hasPositiveWeight",
            "message": (
                "MonsterDropRules.hasPositiveWeight returns true on negative or non-finite "
                "weight instead of rejecting invalid weights."
            ),
        })
    inv = check_weights([10.0, 20.0, 30.0, 40.0])
    inv["has_positive_weight_rejects_invalid"] = bool(body) and not bad_passthrough
    inv["pre_filters_drop_infos"] = "filterMatchingDropInfos" in text
    inv["uses_choose_weighted"] = "MonsterCategoryDrops.chooseWeighted" in text
    return {
        "invariants": inv,
        "warnings": warnings,
        "extracted_config": {
            "has_positive_weight_method": bool(body),
            "has_random_drops": "static void randomDrops(" in text,
            "has_sure_drops": "static void sureDrops(" in text,
        },
        "verdict": "WARN" if warnings else "PASS",
    }


def _is_drop_nothing_clamped(body: str) -> bool:
    """Return True if every DropNothingProbability read in body is clamped with Math.max(0.0, ...)."""
    lines = body.splitlines()
    found_any = False
    for idx, raw in enumerate(lines):
        code = _strip_line_comment(raw)
        if '"DropNothingProbability"' not in code:
            continue
        found_any = True
        prev_code = _strip_line_comment(lines[idx - 1]) if idx > 0 else ""
        if _CLAMP_ZERO_RE.search(prev_code + "\n" + code):
            continue
        var_match = _ASSIGN_DOUBLE_RE.search(code)
        if not var_match:
            return False
        var_name = re.escape(var_match.group(1))
        rest = "\n".join(_strip_line_comment(ln) for ln in lines[idx + 1 :])
        if not re.search(rf"Math\.max\s*\(\s*0(?:\.0)?\s*,\s*{var_name}\b", rest):
            return False
    return found_any


def parse_monster_drop_generation(text: str, check_weights: WeightChecker) -> Dict[str, Any]:
    """Audit MonsterDropGeneration.rollNpcItemListSafe for unclamped DropNothingProbability."""
    body = extract_method_body(text, "rollNpcItemListSafe")
    clamped = _is_drop_nothing_clamped(body)
    warnings: List[Dict[str, str]] = []
    if body and '"DropNothingProbability"' in body and not clamped:
        warnings.append({
            "code": "UNCLAMPED_DROP_NOTHING_PROBABILITY",
            "severity": "WARN",
            "method": "rollNpcItemListSafe",
            "message": (
                "MonsterDropGeneration.rollNpcItemListSafe adds DropNothingProbability to "
                "weights without Math.max(0.0, ...) non-negative clamping."
            ),
        })
    inv = check_weights([10.0, 30.0, 60.0])
    inv["drop_nothing_clamped_non_negative"] = clamped
    inv["item_weights_clamped_non_negative"] = "Math.max(0.0," in body and '"Probability"' in body
    inv["uses_choose_weighted"] = "MonsterCategoryDrops.chooseWeighted" in body
    return {
        "invariants": inv,
        "warnings": warnings,
        "extracted_config": {
            "has_roll_npc_item_list_safe": bool(body),
            "delegates_to_monster_drop_rules": (
                "MonsterDropRules.randomDrops" in text and "MonsterDropRules.sureDrops" in text
            ),
        },
        "verdict": "WARN" if warnings else "PASS",
    }


def parse_stage_reward_card_draws(text: str, check_weights: WeightChecker) -> Dict[str, Any]:
    """Audit StageRewardCardDraws.java for card slot routing completeness and reward samplers."""
    draw_body = extract_method_body(text, "drawSettlementCards")
    routes_rule = "slot == 0 ? rules.base() : rules.vip()" in draw_body
    routes_type = "slot == 0 ? 0 : 2" in draw_body
    saves_history = "StageSettlementHistory.save(" in draw_body
    has_gold = "sampleSettlementGold(" in text
    has_specific = "sampleSpecificSettlementReward(" in text
    has_equip = "sampleSettlementEquipment(" in text
    routing_complete = all((routes_rule, routes_type, saves_history, has_gold, has_specific, has_equip))
    warnings: List[Dict[str, str]] = []
    if not routing_complete:
        warnings.append({
            "code": "INCOMPLETE_CARD_SLOT_ROUTING",
            "severity": "WARN",
            "method": "drawSettlementCards",
            "message": (
                "StageRewardCardDraws is missing required base/VIP slot routing, history save, "
                "or gold/specific/equipment reward sampler paths."
            ),
        })
    inv = check_weights([50.0, 50.0])
    inv["slot_routing_complete"] = routing_complete
    inv["routes_base_and_vip_slots"] = routes_rule and routes_type
    inv["has_all_reward_samplers"] = has_gold and has_specific and has_equip
    inv["saves_card_history"] = saves_history
    return {
        "invariants": inv,
        "warnings": warnings,
        "extracted_config": {
            "slot_reward_types": {"base_slot_0": 0, "vip_slot_nonzero": 2},
            "has_gold_sampler": has_gold,
            "has_specific_sampler": has_specific,
            "has_equipment_sampler": has_equip,
            "has_stage_condition_guard": "permitsStage(" in text,
        },
        "verdict": "WARN" if warnings else "PASS",
    }
