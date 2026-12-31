# 【模块职责】只读审计 P6 技能标签覆盖率，按 32 职业分支统计并生成 EX/GRAB 缺口候选草案。
# 【上游入口与下游输出】读取 p6-verified-skill-tags.tsv、locale_zh.json 及可选 SkillList.xml，输出结构化 JSON 与审阅草案。
# 【线程模型与不变量】纯只读解析且无共享可变状态；严禁向 src/main/resources 写入，候选草案不得自动覆盖生产标签。
# 【安全修改指南】增改筛选规则前先更新 test_l115_p6_tag_audit.py，任何候选入库前必须经原版 XML 核验。

from __future__ import annotations

import argparse
import collections
import json
import re
import xml.etree.ElementTree as ET
from pathlib import Path

VALID_TAGS = ("CRASH", "EX", "GRAB")
BASELINE_CLASS_LINKED_SKILLS = 490
DRAFT_NOTICE = "仅作初筛草案，入库前须经原版 XML 核验"
SKILL_XML_PREFIX = "/Database/Skill/"

# 32 canonical playable class branches: (branch_id, display_zh, locale_namespace, is_direct)
CLASS_BRANCHES = (
    ("WARRIOR", "剑斗士", "Warrior", False),
    ("GLADIBERSERKER", "斩狂", "Warrior", False),
    ("GIGONGSA", "拳刹", "Warrior", False),
    ("DOOMBLADE", "剑魔", "Warrior", False),
    ("THIEF", "刃武者", "Thief", False),
    ("RIPPER", "风舞星", "Thief", False),
    ("ASSASSIN", "猎刃星", "Thief", False),
    ("MISTRESSOFFENRIR", "天狼星", "Thief", False),
    ("MAGICGUNNER", "控魔师", "MagicGunner", False),
    ("ICEMAGICIAN", "霜语者", "MagicGunner", False),
    ("ARCHITECT", "时空术士", "MagicGunner", False),
    ("DARKSTALKER", "魔影师", "MagicGunner", False),
    ("F_SCYTHE_00", "千月姬", "F_SCYTHE", False),
    ("F_SCYTHE_01", "血妖姬", "F_SCYTHE", False),
    ("F_SCYTHE_02", "邪魂术士", "F_SCYTHE", False),
    ("F_SCYTHE_03", "魅罗刹", "F_SCYTHE", False),
    ("F_LOLITA_00", "次元之女", "F_Lolita", False),
    ("F_LOLITA_01", "缔约者", "F_Lolita", False),
    ("F_LOLITA_02", "御灵者", "F_Lolita", False),
    ("F_LOLITA_03", "符纹者", "F_Lolita", False),
    ("MONK", "天武僧", "Monk", True),
    ("FIGHTER", "夜摩天", "Fighter", True),
    ("GALAXYLORD", "光音天", "GalaxyLord", True),
    ("BLACKLORD", "自在天", "BlackLord", True),
    ("F_WARRIOR", "女剑士", "F_Warrior", False),
    ("F_DOOMBLADE", "鬼剑帝", "F_Warrior", False),
    ("F_GIGONGSA", "烈焰狂花", "F_Warrior", False),
    ("SIDECHARACTER1", "克莱尔", "SideCharacter1", True),
    ("SIDECHARACTER2", "红翎", "SideCharacter2", True),
    ("SIDECHARACTER3", "瑞娜", "SideCharacter3", True),
    ("SIDECHARACTER4", "道士", "SideCharacter4", True),
    ("SIDECHARACTER5", "浪", "SideCharacter5", True),
)

PLAYABLE_NAMESPACES = frozenset(
    {ns for _, _, ns, _ in CLASS_BRANCHES} | {"F_SCYTHE_01", "F_SCYTHE_02"}
)
EX_NAME_RE = re.compile(r"^EX[·.\s]")
GRAB_KEYWORD_RE = re.compile(r"(抓取|投技|擒拿|抱摔|抓起|抓住|抛投|强抓|霸体抓取)")
UNGRABBABLE_RE = re.compile(r"无法抓取")
PASSIVE_OR_SUB_RE = re.compile(
    r"(_Awaken|_Awakening|_FirstAwakening|_SecondAwakening|_Passive|Mastery|_Sub\d*|_Lv\d+)$",
    re.IGNORECASE,
)


def default_repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def load_verified_tags(tsv_path: Path) -> dict[str, str]:
    tags: dict[str, str] = {}
    for line_no, raw in enumerate(tsv_path.read_text(encoding="utf-8").splitlines(), start=1):
        if not raw.strip() or raw.startswith("#"):
            continue
        parts = raw.split("\t")
        if len(parts) != 2 or not parts[0].strip() or parts[1] not in VALID_TAGS:
            raise ValueError(f"Invalid P6 tag row at {tsv_path}:{line_no}: {raw!r}")
        skill_id, tag = parts[0], parts[1]
        if skill_id in tags:
            raise ValueError(f"Duplicate P6 skill tag for {skill_id!r} at line {line_no}")
        tags[skill_id] = tag
    return tags


def is_passive_or_subsegment(skill_id: str, name: str) -> bool:
    if PASSIVE_OR_SUB_RE.search(skill_id):
        return True
    return "[觉醒]" in name or "（被动）" in name or "(被动)" in name


def load_locale_skills(locale_path: Path) -> dict:
    raw = json.loads(locale_path.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError(f"Expected JSON object in {locale_path}")
    names: dict[tuple[str, str], str] = {}
    descs: dict[tuple[str, str], list[str]] = collections.defaultdict(list)
    excluded_ns: set[str] = set()
    for key, value in raw.items():
        if not isinstance(value, str) or not key.startswith("Skill."):
            continue
        parts = key.split(".")
        if len(parts) != 4:
            continue
        _, namespace, skill_id, field = parts
        if namespace not in PLAYABLE_NAMESPACES:
            excluded_ns.add(namespace)
            continue
        if field == "Name":
            names[(namespace, skill_id)] = value
        elif field.startswith("Desc") or field == "InstructionDesc":
            descs[(namespace, skill_id)].append(value)
    return _assemble_locale_records(names, descs, sorted(excluded_ns))


def _assemble_locale_records(
    names: dict[tuple[str, str], str],
    descs: dict[tuple[str, str], list[str]],
    excluded_ns: list[str],
) -> dict:
    records = []
    by_skill_id: dict[str, list[str]] = collections.defaultdict(list)
    filtered_passive = 0
    for (namespace, skill_id), name in sorted(names.items()):
        by_skill_id[skill_id].append(namespace)
        passive_flag = is_passive_or_subsegment(skill_id, name)
        if passive_flag:
            filtered_passive += 1
        records.append({
            "namespace": namespace,
            "skill_id": skill_id,
            "name": name,
            "desc_text": "\n".join(descs.get((namespace, skill_id), [])),
            "is_passive_or_subsegment": passive_flag,
        })
    duplicates = {sid: ns_list for sid, ns_list in sorted(by_skill_id.items()) if len(ns_list) > 1}
    return {
        "records": records,
        "excluded_non_playable_namespaces": excluded_ns,
        "duplicate_skill_ids_across_namespaces": duplicates,
        "filtered_passive_or_subsegment_count": filtered_passive,
    }


def _read_xml_root(xml_path: Path) -> ET.Element:
    raw = xml_path.read_bytes()
    text = raw[2:].decode("utf-16le") if raw.startswith(b"\xff\xfe") else raw.decode("utf-8-sig")
    start = text.find("<")
    if start < 0:
        raise ValueError(f"Empty XML content in {xml_path}")
    return ET.fromstring(text[start:])


def _resolve_skill_xml_files(resource_root: Path) -> list[Path]:
    db_dir = resource_root / "Common" / "Database"
    skill_dir = db_dir / "Skill"
    manifest = db_dir / "SkillList.xml"
    if not manifest.is_file():
        return sorted(skill_dir.rglob("*.xml")) if skill_dir.is_dir() else []
    root = _read_xml_root(manifest)
    resolved_dir = skill_dir.resolve()
    files: list[Path] = []
    seen: set[Path] = set()
    for item in root.findall("./SkillList/item"):
        value = item.get("value", "")
        if not value.startswith(SKILL_XML_PREFIX) or not value.endswith(".xml") or "\\" in value:
            raise ValueError(f"Invalid SkillList.xml resource entry: {value!r}")
        candidate = (resolved_dir / value[len(SKILL_XML_PREFIX) :]).resolve()
        if not candidate.is_relative_to(resolved_dir) or not candidate.is_file():
            raise ValueError(f"Missing or unsafe skill XML path: {value!r}")
        if candidate not in seen:
            seen.add(candidate)
            files.append(candidate)
    return files


def _parse_xml_skill_item(item: ET.Element, source_name: str) -> dict | None:
    id_node = item.find("Id")
    skill_id = id_node.get("value", "").strip() if id_node is not None else ""
    if not skill_id:
        return None
    type_node = item.find("SkillType")
    owner_node = item.find("OwnerClassType")
    detail = item.find("SkillDetailInfo")
    gauge_node = detail.find("ConsumeDeadlyGauge") if detail is not None else None
    gauge_raw = gauge_node.get("value", "0").strip() if gauge_node is not None else "0"
    gauge_val = float(gauge_raw) if gauge_raw else 0.0
    return {
        "skill_id": skill_id,
        "skill_type": type_node.get("value", "").strip().upper() if type_node is not None else "",
        "owner_class_type": owner_node.get("value", "").strip().upper() if owner_node is not None else "",
        "consume_deadly_gauge": gauge_val,
        "source_file": source_name,
    }


def load_xml_skills(resource_root: Path) -> dict[str, dict]:
    xml_skills: dict[str, dict] = {}
    for xml_file in _resolve_skill_xml_files(resource_root):
        root = _read_xml_root(xml_file)
        for item in root.findall("./Skills/item"):
            parsed = _parse_xml_skill_item(item, xml_file.name)
            if parsed is not None:
                xml_skills[parsed["skill_id"]] = parsed
    return xml_skills


def _is_active_record(record: dict, xml_skills: dict[str, dict]) -> bool:
    xml_info = xml_skills.get(record["skill_id"])
    if xml_info is not None:
        return xml_info["skill_type"] == "ACTIVE"
    return not record["is_passive_or_subsegment"]


def _detect_missing_ex(
    records: list[dict],
    verified_tags: dict[str, str],
    xml_skills: dict[str, dict],
) -> tuple[list[dict], list[dict]]:
    tagged_ex_by_name: dict[str, list[str]] = collections.defaultdict(list)
    for rec in records:
        if verified_tags.get(rec["skill_id"]) == "EX":
            tagged_ex_by_name[rec["name"]].append(rec["skill_id"])
    missing: list[dict] = []
    collisions: list[dict] = []
    for rec in records:
        if not _is_active_record(rec, xml_skills):
            continue
        is_ex_named = bool(EX_NAME_RE.search(rec["name"])) or rec["skill_id"].endswith("_EX")
        current_tag = verified_tags.get(rec["skill_id"], "SKILL")
        if not is_ex_named or current_tag == "EX":
            continue
        xml_info = xml_skills.get(rec["skill_id"])
        same_name_tagged = sorted(tagged_ex_by_name.get(rec["name"], []))
        if same_name_tagged:
            collisions.append({
                "skill_id": rec["skill_id"],
                "name": rec["name"],
                "already_tagged_ex_ids": same_name_tagged,
            })
        missing.append({
            "skill_id": rec["skill_id"],
            "locale_namespace": rec["namespace"],
            "owner_class_type": xml_info["owner_class_type"] if xml_info else None,
            "name": rec["name"],
            "current_tag": current_tag,
            "suggested_tag": "EX",
            "xml_consume_deadly_gauge": xml_info["consume_deadly_gauge"] if xml_info else None,
            "duplicate_name_with_tagged_skills": same_name_tagged,
            "requires_xml_verification": True,
            "draft_notice": DRAFT_NOTICE,
        })
    return missing, collisions


def _detect_grab_candidates(
    records: list[dict],
    verified_tags: dict[str, str],
    xml_skills: dict[str, dict],
) -> list[dict]:
    candidates: list[dict] = []
    for rec in records:
        if not _is_active_record(rec, xml_skills):
            continue
        combined = f"{rec['name']}\n{rec['desc_text']}"
        cleaned = UNGRABBABLE_RE.sub("", combined)
        matched = sorted(set(GRAB_KEYWORD_RE.findall(cleaned)))
        if not matched:
            continue
        xml_info = xml_skills.get(rec["skill_id"])
        candidates.append({
            "skill_id": rec["skill_id"],
            "locale_namespace": rec["namespace"],
            "owner_class_type": xml_info["owner_class_type"] if xml_info else None,
            "name": rec["name"],
            "current_tag": verified_tags.get(rec["skill_id"], "SKILL"),
            "suggested_tag": "GRAB",
            "matched_keywords": matched,
            "has_ungrabbable_clause": bool(UNGRABBABLE_RE.search(combined)),
            "requires_xml_verification": True,
            "draft_notice": DRAFT_NOTICE,
        })
    return candidates


def _empty_bucket() -> dict:
    return {
        "total_skills": 0,
        "tagged_skills": 0,
        "tag_counts": {tag: 0 for tag in VALID_TAGS},
        "unmapped_ex_count": 0,
        "grab_candidate_count": 0,
    }


def _build_namespace_stats(
    records: list[dict],
    verified_tags: dict[str, str],
    missing_ex: list[dict],
    grab_candidates: list[dict],
) -> dict[str, dict]:
    by_ns = {ns: _empty_bucket() for ns in sorted(PLAYABLE_NAMESPACES)}
    for rec in records:
        bucket = by_ns[rec["namespace"]]
        bucket["total_skills"] += 1
        tag = verified_tags.get(rec["skill_id"])
        if tag is not None:
            bucket["tagged_skills"] += 1
            bucket["tag_counts"][tag] += 1
    for item in missing_ex:
        by_ns[item["locale_namespace"]]["unmapped_ex_count"] += 1
    for item in grab_candidates:
        by_ns[item["locale_namespace"]]["grab_candidate_count"] += 1
    return by_ns


def _build_xml_branch_stats(
    xml_skills: dict[str, dict],
    verified_tags: dict[str, str],
    missing_ex: list[dict],
    grab_candidates: list[dict],
) -> dict[str, dict]:
    by_branch = {branch_id: _empty_bucket() for branch_id, _, _, _ in CLASS_BRANCHES}
    for info in xml_skills.values():
        owner = info["owner_class_type"]
        if owner not in by_branch or info["skill_type"] != "ACTIVE":
            continue
        bucket = by_branch[owner]
        bucket["total_skills"] += 1
        tag = verified_tags.get(info["skill_id"])
        if tag is not None:
            bucket["tagged_skills"] += 1
            bucket["tag_counts"][tag] += 1
    for item in missing_ex:
        owner = item["owner_class_type"]
        if owner in by_branch:
            by_branch[owner]["unmapped_ex_count"] += 1
    for item in grab_candidates:
        owner = item["owner_class_type"]
        if owner in by_branch:
            by_branch[owner]["grab_candidate_count"] += 1
    return by_branch


def _build_class_branch_report(
    ns_stats: dict[str, dict],
    xml_stats: dict[str, dict] | None,
) -> list[dict]:
    rows = []
    for branch_id, display_zh, locale_ns, is_direct in CLASS_BRANCHES:
        if xml_stats is not None:
            bucket, resolution = xml_stats[branch_id], "xml_owner_class"
        else:
            bucket = ns_stats[locale_ns]
            resolution = "direct_locale_namespace" if is_direct else "shared_locale_namespace"
        total, tagged = bucket["total_skills"], bucket["tagged_skills"]
        rows.append({
            "branch_id": branch_id,
            "display_name": display_zh,
            "locale_namespace": locale_ns,
            "resolution": resolution,
            "total_skills": total,
            "tagged_skills": tagged,
            "coverage_ratio": round(tagged / total, 4) if total > 0 else 0.0,
            "tag_counts": dict(bucket["tag_counts"]),
            "unmapped_ex_count": bucket["unmapped_ex_count"],
            "grab_candidate_count": bucket["grab_candidate_count"],
        })
    return rows


def _build_candidate_draft(missing_ex: list[dict], grab_candidates: list[dict]) -> dict:
    lines = [
        f"# {DRAFT_NOTICE}",
        "# 严禁凭名称自动覆盖 server-source/src/main/resources/p6-verified-skill-tags.tsv",
    ]
    for item in missing_ex:
        lines.append(
            f"# DRAFT_EX\t{item['skill_id']}\tEX\t{item['locale_namespace']}\t{item['name']}"
        )
    for item in grab_candidates:
        lines.append(
            f"# DRAFT_GRAB\t{item['skill_id']}\tGRAB\t{item['locale_namespace']}\t"
            f"{item['name']}\tcurrent={item['current_tag']}"
        )
    return {
        "notice": DRAFT_NOTICE,
        "read_only": True,
        "auto_apply_forbidden": True,
        "tsv_draft_lines": lines,
    }


def _build_summary(
    verified_tags: dict[str, str],
    xml_skills: dict[str, dict],
    branches: list[dict],
    missing_ex: list[dict],
    grab_candidates: list[dict],
) -> tuple[dict, list[str], list[str]]:
    tag_counts = {tag: sum(1 for val in verified_tags.values() if val == tag) for tag in VALID_TAGS}
    zero_cov = [b["branch_id"] for b in branches if b["tagged_skills"] == 0]
    zero_crash = [b["branch_id"] for b in branches if b["tag_counts"]["CRASH"] == 0]
    zero_grab = [b["branch_id"] for b in branches if b["tag_counts"]["GRAB"] == 0]
    summary = {
        "total_verified_tags": len(verified_tags),
        "baseline_class_linked_skills": BASELINE_CLASS_LINKED_SKILLS,
        "coverage_ratio_vs_baseline": round(len(verified_tags) / BASELINE_CLASS_LINKED_SKILLS, 4),
        "tag_counts": tag_counts,
        "xml_loaded": bool(xml_skills),
        "xml_active_skill_count": sum(1 for s in xml_skills.values() if s["skill_type"] == "ACTIVE"),
        "branch_count": len(branches),
        "zero_coverage_branch_count": len(zero_cov),
        "zero_crash_branch_count": len(zero_crash),
        "zero_grab_branch_count": len(zero_grab),
        "missing_ex_skill_count": len(missing_ex),
        "grab_candidate_count": len(grab_candidates),
    }
    return summary, zero_cov, zero_crash


def audit_p6_tags(tsv_path: Path, locale_path: Path, resource_root: Path | None = None) -> dict:
    verified_tags = load_verified_tags(tsv_path)
    locale_data = load_locale_skills(locale_path)
    xml_skills = load_xml_skills(resource_root) if resource_root is not None else {}
    records = locale_data["records"]
    missing_ex, ex_collisions = _detect_missing_ex(records, verified_tags, xml_skills)
    grab_candidates = _detect_grab_candidates(records, verified_tags, xml_skills)
    ns_stats = _build_namespace_stats(records, verified_tags, missing_ex, grab_candidates)
    xml_stats = (
        _build_xml_branch_stats(xml_skills, verified_tags, missing_ex, grab_candidates)
        if xml_skills
        else None
    )
    branches = _build_class_branch_report(ns_stats, xml_stats)
    summary, zero_cov, zero_crash = _build_summary(
        verified_tags, xml_skills, branches, missing_ex, grab_candidates
    )
    return {
        "summary": summary,
        "class_branches": branches,
        "locale_namespaces": ns_stats,
        "zero_coverage_branches": zero_cov,
        "zero_crash_branches": zero_crash,
        "missing_ex_skills": missing_ex,
        "grab_candidates": grab_candidates,
        "candidate_draft": _build_candidate_draft(missing_ex, grab_candidates),
        "interference_diagnostics": {
            "excluded_non_playable_namespaces": locale_data["excluded_non_playable_namespaces"],
            "duplicate_skill_ids_across_namespaces": locale_data["duplicate_skill_ids_across_namespaces"],
            "filtered_passive_or_subsegment_count": locale_data["filtered_passive_or_subsegment_count"],
            "duplicate_ex_name_collisions": ex_collisions,
        },
    }


def refuse_production_resource_write(output_path: Path) -> None:
    normalized = output_path.resolve().as_posix()
    if "/src/main/resources/" in normalized or normalized.endswith("/src/main/resources"):
        raise ValueError(f"Refusing to write audit output into production resources: {output_path}")


def _write_safe_output(output_path: Path, text: str) -> None:
    refuse_production_resource_write(output_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(text, encoding="utf-8")


def main(argv: list[str] | None = None) -> int:
    res_dir = default_repo_root() / "server-source/src/main/resources"
    parser = argparse.ArgumentParser(description="Read-only P6 skill tag coverage auditor")
    parser.add_argument("--tsv", type=Path, default=res_dir / "p6-verified-skill-tags.tsv")
    parser.add_argument("--locale", type=Path, default=res_dir / "locale_zh.json")
    parser.add_argument("--resource-root", type=Path, default=None)
    parser.add_argument("--output-json", type=Path, default=None)
    parser.add_argument("--output-draft", type=Path, default=None)
    args = parser.parse_args(argv)
    report = audit_p6_tags(args.tsv, args.locale, args.resource_root)
    payload = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output_json is not None:
        _write_safe_output(args.output_json, payload)
    else:
        print(payload, end="")
    if args.output_draft is not None:
        draft_text = "\n".join(report["candidate_draft"]["tsv_draft_lines"]) + "\n"
        _write_safe_output(args.output_draft, draft_text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
