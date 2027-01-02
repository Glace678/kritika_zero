# 【模块职责】实现双模式输入加载、60 秒木桩/霸体 Boss 离散事件循环调度、边际曲线与离群统计。
# 【上游入口与下游输出】由 l115_class_dps_matrix 调用；消费基线 JSON 或只读 XML，输出全 32 职业指标矩阵。
# 【线程模型与不变量】单线程确定性仿真；零冷却强制 150ms 全局锁；绝不修改任何原版 XML 资产。
# 【安全修改指南】调整调度器或 XML 解析后须运行 test_l115_class_dps_matrix.py 验证双模式与性能门禁。

"""Dual-mode 60s discrete-event rotation simulator and statistical analyzer."""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass
import json
import math
from pathlib import Path
import statistics
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple
from xml.etree import ElementTree

from l115_anomaly_detector import AnomalyFinding, detect_skill_anomalies, detect_target_anomalies
from l115_formulas import (
    Actor,
    Attack,
    BalanceProfile,
    FormulaTables,
    GLOBAL_ZERO_CD_LOCKOUT_MS,
    PHASE4_PROFILE,
    roll_damage,
    zenith_growth_at,
)
from l115_toughness import ToughnessState, load_p6_skill_tags


SIM_DURATION_MS = 60_000
BURST_WINDOW_MS = 5_000
DEFAULT_LEVELS = (30, 50, 70)


@dataclass(frozen=True)
class SkillSpec:
    skill_id: str
    attack_power_rate: float
    attack_power_rate_per_level: float
    attack_num: int
    cooldown_sec: float
    cast_duration_sec: float
    elemental: str
    physical: str
    hit_type: str
    is_basic: bool = False
    priority: int = 10
    max_level: int = 20


def load_baseline_json(path: Path) -> Dict[str, Any]:
    return json.loads(path.read_text(encoding="utf-8"))


def _read_xml(path: Path) -> ElementTree.Element:
    data = path.read_bytes()
    encoding = "utf-16" if data.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
    return ElementTree.fromstring(data.decode(encoding))


def _xml_val(node: ElementTree.Element, sub_path: str) -> str:
    elem = node.find(sub_path)
    return "" if elem is None else elem.get("value", "")


def load_skills_from_resource_root(
    resource_root: Path,
    p6_tags: Mapping[str, str],
) -> Tuple[Dict[str, List[SkillSpec]], Dict[str, Any]]:
    """Read-only parse of Common/Database/SkillList.xml and Skill/*.xml when present."""
    db_root = resource_root / "Common" / "Database"
    manifest = db_root / "SkillList.xml"
    if not manifest.is_file():
        return {}, {"private_xml_available": False, "parsed_skill_files": 0, "parsed_skills": 0}
    by_class: Dict[str, List[SkillSpec]] = {}
    parsed_files = 0
    parsed_skills = 0
    for item in _read_xml(manifest).findall("SkillList/item"):
        rel = item.get("value", "").removeprefix("/Database/").partition("|")[0]
        if not rel or ".." in Path(rel).parts:
            continue
        skill_file = db_root / rel
        if not skill_file.is_file():
            continue
        parsed_files += 1
        for node in _read_xml(skill_file).findall("Skills/item"):
            spec = _parse_skill_node(node, p6_tags)
            if spec is None:
                continue
            owner = _xml_val(node, "OwnerClassType").strip().upper()
            if owner:
                by_class.setdefault(owner, []).append(spec)
                parsed_skills += 1
    meta = {
        "private_xml_available": parsed_skills > 0,
        "parsed_skill_files": parsed_files,
        "parsed_skills": parsed_skills,
    }
    return by_class, meta


def _parse_max_level(raw: str, default: int = 20) -> int:
    text = raw.strip()
    if not text:
        return default
    try:
        return max(1, int(text))
    except ValueError:
        return default


def _parse_skill_node(node: ElementTree.Element, p6_tags: Mapping[str, str]) -> Optional[SkillSpec]:
    if _xml_val(node, "SkillType") != "ACTIVE":
        return None
    sid = _xml_val(node, "Id")
    if not sid:
        return None
    try:
        rate = float(_xml_val(node, "SkillDetailInfo/AttackPowerRate")) / 100.0
        growth = float(_xml_val(node, "SkillDetailInfo/AttackPowerRatePerLevel") or "0") / 100.0
        hits = int(_xml_val(node, "SkillDetailInfo/AttackNum") or "1")
        cooldown = float(_xml_val(node, "SkillDetailInfo/Cooldown") or "0")
    except ValueError:
        return None
    if not math.isfinite(rate) or rate <= 0.0 or hits < 1 or hits > 256:
        return None
    norm_growth = max(0.0, growth) if math.isfinite(growth) else 0.0
    max_level = _parse_max_level(_xml_val(node, "SkillDetailInfo/MaxLevel"))
    hit_type = p6_tags.get(sid, "SKILL")
    cast_sec = max(0.35, min(1.8, 0.30 + 0.06 * hits))
    priority = _skill_priority(hit_type)
    return SkillSpec(
        skill_id=sid,
        attack_power_rate=rate,
        attack_power_rate_per_level=norm_growth,
        attack_num=hits,
        cooldown_sec=max(0.0, cooldown),
        cast_duration_sec=cast_sec,
        elemental=_xml_val(node, "ElementalAttribute"),
        physical=_xml_val(node, "PhysicalAttribute"),
        hit_type=hit_type,
        is_basic=False,
        priority=priority,
        max_level=max_level,
    )


def build_player_actor(baseline: Mapping[str, Any], cls_entry: Mapping[str, Any], level: int) -> Actor:
    """Build deterministic PvE player actor stats anchored on ZenithGrowth and level baseline."""
    zen_atk, zen_hp = zenith_growth_at(level)
    lv_cfg = baseline["level_anchors"][str(level)]
    elem = str(cls_entry.get("primary_element", "Fire"))
    stats: Dict[str, float] = {
        "AttackPower": float(zen_atk) * float(lv_cfg["gear_attack_multiplier"]),
        "MaxHp": float(zen_hp) * float(lv_cfg["gear_hp_multiplier"]),
        "HitRating": float(lv_cfg["player_hit_rating"]),
        "CriticalRating": float(lv_cfg["player_crit_rating"]),
        "CriticalDamageRate": float(lv_cfg["player_crit_damage_rate"]),
        "CriticalBonusRate": 0.0,
        "PenetrationRating": float(lv_cfg["player_penetration_rating"]),
        "DamagePlusRate": float(lv_cfg["player_damage_plus_rate"]),
        "DamagePlus": 0.0,
        "BackAtkDmgRate": 1.5,
        "ElementalEnchantDamageBonus": 0.003,
        f"ElementalEnchant{elem}Level": float(lv_cfg["player_elemental_enchant"]),
    }
    return Actor(level=level, player=True, rank="PLAYER", stats=stats)


def build_target_actor(baseline: Mapping[str, Any], level: int, rank: str) -> Tuple[Actor, float]:
    """Build Training Dummy (NORMAL) or Super-Armor Boss (BOSS) actor and MaxHp."""
    npc_cfg = baseline["npc_targets"][str(level)]
    max_hp = float(npc_cfg["boss_max_hp"] if rank == "BOSS" else npc_cfg["dummy_max_hp"])
    resist = float(npc_cfg["elemental_resist"])
    stats: Dict[str, float] = {
        "Armor": max(0.0, float(npc_cfg["armor"])),
        "EvadeCriticalRating": float(npc_cfg["evade_critical_rating"]),
        "DamageMinusRate": 0.0,
        "Resist_Fire": resist,
        "Resist_Ice": resist,
        "Resist_Elec": resist,
        "Resist_Dark": resist,
        "Resist_Poison": resist,
    }
    return Actor(level=level, player=False, rank=rank, stats=stats), max_hp


def _effective_skill_rate(skill: SkillSpec, level: int) -> float:
    skill_lv = max(1, min(max(1, skill.max_level), (level - 10) // 3))
    return skill.attack_power_rate + skill.attack_power_rate_per_level * (skill_lv - 1)


def _skill_priority(hit_type: str) -> int:
    if hit_type == "EX":
        return 1
    if hit_type in ("CRASH", "GRAB"):
        return 2
    return 3


def _select_next_skill(skills: Sequence[SkillSpec], ready_at: Mapping[str, int], now_ms: int) -> SkillSpec:
    best: Optional[SkillSpec] = None
    for skill in skills:
        if ready_at[skill.skill_id] <= now_ms:
            if best is None or skill.priority < best.priority:
                best = skill
    return best if best is not None else skills[-1]


def _execute_hit_segment(
    tables: FormulaTables,
    profile: BalanceProfile,
    use_zenith: bool,
    actor: Actor,
    target: Actor,
    skill: SkillSpec,
    per_hit_rate: float,
    hit_ms: int,
    seg: int,
    toughness: Optional[ToughnessState],
) -> float:
    broken_now = False
    vuln_mult = 1.0
    if toughness is not None:
        vuln_mult = toughness.damage_multiplier(hit_ms)
        broken_now = toughness.broken
    atk = Attack(
        power_rate=per_hit_rate,
        back_attack=(seg % 3 == 0),
        elemental=skill.elemental,
        physical=skill.physical,
        super_armor=(toughness is not None and not broken_now),
        posture_broken=broken_now,
    )
    dmg = roll_damage(tables, profile, use_zenith, actor, target, atk).expected_amount
    if not use_zenith and toughness is not None:
        dmg *= vuln_mult
    if toughness is not None:
        toughness.apply_hit(hit_ms, per_hit_rate, dmg, skill.hit_type, skill.elemental, skill.physical)
    return dmg


def simulate_rotation_60s(
    tables: FormulaTables,
    profile: BalanceProfile,
    use_zenith: bool,
    actor: Actor,
    target: Actor,
    skills: Sequence[SkillSpec],
    toughness: Optional[ToughnessState],
) -> Dict[str, float]:
    """Run a 60,000ms discrete-event rotation returning burst 5s, sustained 60s, and break/s."""
    ready_at = {s.skill_id: 0 for s in skills}
    now_ms = 0
    total_damage = 0.0
    window: deque[Tuple[int, float]] = deque()
    window_sum = 0.0
    peak_5s_damage = 0.0
    casts = 0
    while now_ms < SIM_DURATION_MS:
        skill = _select_next_skill(skills, ready_at, now_ms)
        casts += 1
        cast_ms = max(GLOBAL_ZERO_CD_LOCKOUT_MS, int(round(skill.cast_duration_sec * 1000.0)))
        cd_ms = max(GLOBAL_ZERO_CD_LOCKOUT_MS, int(round(skill.cooldown_sec * 1000.0)))
        ready_at[skill.skill_id] = now_ms + cd_ms
        per_hit_rate = _effective_skill_rate(skill, actor.level) / float(max(1, skill.attack_num))
        hit_step_ms = max(1, cast_ms // max(1, skill.attack_num))
        for seg in range(skill.attack_num):
            hit_ms = now_ms + seg * hit_step_ms
            if hit_ms >= SIM_DURATION_MS:
                break
            dmg = _execute_hit_segment(
                tables, profile, use_zenith, actor, target, skill, per_hit_rate, hit_ms, seg, toughness
            )
            total_damage += dmg
            window.append((hit_ms, dmg))
            window_sum += dmg
            while window and hit_ms - window[0][0] > BURST_WINDOW_MS:
                window_sum -= window.popleft()[1]
            peak_5s_damage = max(peak_5s_damage, window_sum)
        now_ms += cast_ms
    dur_sec = SIM_DURATION_MS / 1000.0
    return {
        "burst_5s_dps": peak_5s_damage / (BURST_WINDOW_MS / 1000.0),
        "sustained_60s_dps": total_damage / dur_sec,
        "toughness_break_per_sec": 0.0 if toughness is None else toughness.total_depleted / dur_sec,
        "boss_break_count": 0.0 if toughness is None else float(toughness.break_count),
        "total_casts": float(casts),
    }


def compute_marginal_curves(
    tables: FormulaTables,
    baseline: Mapping[str, Any],
    use_zenith: bool,
) -> Dict[str, List[Dict[str, float]]]:
    """Compute Lv.70 marginal DPS gain curves for Penetration, CriticalRating, and ElementalEnchant."""
    sample_cls = baseline["classes"][0]
    base_actor = build_player_actor(baseline, sample_cls, 70)
    boss_target, _ = build_target_actor(baseline, 70, "BOSS")
    elem = str(sample_cls["primary_element"])
    atk = Attack(power_rate=3.0, elemental=elem, physical="Slash")
    specs = (
        ("penetration", "PenetrationRating", range(0, 10001, 1000)),
        ("critical", "CriticalRating", range(0, 4001, 400)),
        ("elemental", f"ElementalEnchant{elem}Level", range(0, 501, 50)),
    )
    curves: Dict[str, List[Dict[str, float]]] = {}
    for key, stat_name, values in specs:
        points: List[Dict[str, float]] = []
        prev_dmg: Optional[float] = None
        for val in values:
            mod_stats = dict(base_actor.stats)
            mod_stats[stat_name] = float(val)
            mod_actor = Actor(level=70, player=True, rank="PLAYER", stats=mod_stats)
            dmg = roll_damage(tables, PHASE4_PROFILE, use_zenith, mod_actor, boss_target, atk).expected_amount
            gain_pct = 0.0 if prev_dmg is None else ((dmg - prev_dmg) / prev_dmg) * 100.0
            points.append({"rating_value": float(val), "expected_hit_damage": round(dmg, 2), "marginal_gain_pct": round(gain_pct, 4)})
            prev_dmg = dmg
        curves[key] = points
    return curves


def _baseline_skills_for_class(cls_entry: Mapping[str, Any]) -> List[SkillSpec]:
    specs: List[SkillSpec] = []
    for item in cls_entry["skills"]:
        specs.append(
            SkillSpec(
                skill_id=str(item["skill_id"]),
                attack_power_rate=float(item["attack_power_rate"]),
                attack_power_rate_per_level=float(item.get("attack_power_rate_per_level", 0.15)),
                attack_num=int(item["attack_num"]),
                cooldown_sec=float(item["cooldown_sec"]),
                cast_duration_sec=float(item["cast_duration_sec"]),
                elemental=str(item.get("elemental", "")),
                physical=str(item.get("physical", "")),
                hit_type=str(item.get("hit_type", "SKILL")),
                is_basic=bool(item.get("is_basic", False)),
                priority=int(item.get("priority", 3)),
            )
        )
    return specs


def _annotate_z_scores(
    class_results: List[Dict[str, Any]],
    levels: Sequence[int],
) -> Dict[str, Any]:
    by_level: Dict[str, Any] = {}
    for lv in levels:
        lv_key = str(lv)
        sust = [c["levels"][lv_key]["sustained_60s_dps"] for c in class_results]
        burst = [c["levels"][lv_key]["burst_5s_dps"] for c in class_results]
        tbreak = [c["levels"][lv_key]["toughness_break_per_sec"] for c in class_results]
        mean_s = statistics.fmean(sust)
        std_s = statistics.pstdev(sust) if len(sust) > 1 else 0.0
        outliers: List[str] = []
        for c in class_results:
            val = c["levels"][lv_key]["sustained_60s_dps"]
            z = 0.0 if std_s <= 1e-9 else (val - mean_s) / std_s
            c["levels"][lv_key]["sustained_dps_z_score"] = round(z, 4)
            c["levels"][lv_key]["is_outlier"] = abs(z) >= 2.0
            if abs(z) >= 2.0:
                outliers.append(c["class_id"])
        by_level[lv_key] = {
            "sustained_dps_mean": round(mean_s, 2),
            "sustained_dps_std": round(std_s, 2),
            "sustained_dps_max_min_ratio": round(max(sust) / max(1e-9, min(sust)), 4),
            "burst_5s_dps_max_min_ratio": round(max(burst) / max(1e-9, min(burst)), 4),
            "toughness_break_max_min_ratio": round(max(tbreak) / max(1e-9, min(tbreak)), 4),
            "outlier_classes": outliers,
        }
    return {"by_level": by_level}


def _simulate_class_entry(
    tables: FormulaTables,
    baseline: Mapping[str, Any],
    cls_entry: Mapping[str, Any],
    skills: Sequence[SkillSpec],
    skill_source: str,
    levels: Sequence[int],
    use_zenith: bool,
) -> Tuple[Dict[str, Any], List[AnomalyFinding]]:
    findings = detect_skill_anomalies(
        [
            {
                "skill_id": s.skill_id,
                "attack_power_rate": s.attack_power_rate,
                "cooldown_sec": s.cooldown_sec,
                "attack_num": s.attack_num,
                "is_basic": s.is_basic,
            }
            for s in skills
        ]
    )
    lv_map: Dict[str, Any] = {}
    for lv in levels:
        player = build_player_actor(baseline, cls_entry, lv)
        dummy, _ = build_target_actor(baseline, lv, "NORMAL")
        boss, boss_hp = build_target_actor(baseline, lv, "BOSS")
        findings.extend(detect_target_anomalies(boss.stats, f"Boss_Lv{lv}"))
        dummy_res = simulate_rotation_60s(tables, PHASE4_PROFILE, use_zenith, player, dummy, skills, None)
        tg_state = ToughnessState(boss_hp * PHASE4_PROFILE.toughness_boss_hp_share, False, PHASE4_PROFILE)
        boss_res = simulate_rotation_60s(tables, PHASE4_PROFILE, use_zenith, player, boss, skills, tg_state)
        lv_map[str(lv)] = {
            "dummy_sustained_60s_dps": round(dummy_res["sustained_60s_dps"], 2),
            "dummy_burst_5s_dps": round(dummy_res["burst_5s_dps"], 2),
            "sustained_60s_dps": round(boss_res["sustained_60s_dps"], 2),
            "burst_5s_dps": round(boss_res["burst_5s_dps"], 2),
            "toughness_break_per_sec": round(boss_res["toughness_break_per_sec"], 2),
            "boss_break_count": int(boss_res["boss_break_count"]),
            "skill_source": skill_source,
        }
    record = {
        "class_id": str(cls_entry["class_id"]),
        "root_class": cls_entry["root_class"],
        "display_name_zh": cls_entry["display_name_zh"],
        "action_file": cls_entry["action_file"],
        "primary_element": cls_entry["primary_element"],
        "levels": lv_map,
    }
    return record, findings


def run_full_matrix(
    baseline_path: Path,
    resource_root: Optional[Path] = None,
    repo_root: Optional[Path] = None,
    levels: Sequence[int] = DEFAULT_LEVELS,
    use_zenith: bool = True,
) -> Dict[str, Any]:
    """Run the complete 32-class dual-mode balance matrix simulation."""
    baseline = load_baseline_json(baseline_path)
    tables = FormulaTables.from_baseline(baseline)
    p6_tags = load_p6_skill_tags(repo_root)
    xml_skills: Dict[str, List[SkillSpec]] = {}
    xml_meta: Dict[str, Any] = {"private_xml_available": False, "parsed_skill_files": 0, "parsed_skills": 0}
    if resource_root is not None:
        tables = FormulaTables.from_resource_root(resource_root, tables)
        xml_skills, xml_meta = load_skills_from_resource_root(resource_root, p6_tags)
    class_results: List[Dict[str, Any]] = []
    live_anomalies: List[AnomalyFinding] = []
    for cls_entry in baseline["classes"]:
        cid = str(cls_entry["class_id"])
        source = "xml" if cid in xml_skills else "offline_baseline"
        skills = xml_skills.get(cid) or _baseline_skills_for_class(cls_entry)
        record, findings = _simulate_class_entry(tables, baseline, cls_entry, skills, source, levels, use_zenith)
        class_results.append(record)
        live_anomalies.extend(findings)
    return {
        "metadata": {
            "input_mode": "resource_root_xml" if xml_meta["private_xml_available"] else "offline_baseline",
            "private_xml_available": xml_meta["private_xml_available"],
            "parsed_skill_files": xml_meta["parsed_skill_files"],
            "parsed_skills": xml_meta["parsed_skills"],
            "formula_track": "zenith" if use_zenith else "phase4",
            "levels": list(levels),
            "class_count": len(class_results),
            "root_class_count": len({c["root_class"] for c in class_results}),
        },
        "summary": _annotate_z_scores(class_results, levels),
        "marginal_curves": compute_marginal_curves(tables, baseline, use_zenith),
        "live_anomaly_count": len(live_anomalies),
        "classes": class_results,
    }
