# 【模块职责】只读解析原版技能与投射物 XML 清单及目录，还原服务端注册目录的字段读取语义。
# 【上游入口与下游输出】供 l115_skill_guardrail_audit 在提供 --resource-root 时调用；返回只读技能记录列表。
# 【线程模型与不变量】无状态纯只读文件解析，按 BOM 自动解码 UTF-16/UTF-8，不修改任何资源文件。
# 【安全修改指南】若 SkillManifest 或 RegisteredProjectileCatalog 的 XML 过滤条件变化，需同步更新本文件。

#!/usr/bin/env python3
"""Read-only XML reader for SkillList/ProjectileList manifests and skill definitions."""

from __future__ import annotations

from dataclasses import dataclass
import math
from pathlib import Path
import re
import xml.etree.ElementTree as ET

BASIC_SKILL_RE = re.compile(
    r"(?:^|_)(?:normal|basic|combo|dashattack|jumpattack|airattack|defaultattack)(?:$|_|\d)",
    re.IGNORECASE,
)
AWAKEN_EX_RE = re.compile(r"(?:^|_)(?:ex|awaken|awakening|ultimate|deadly)(?:$|_|\d)", re.IGNORECASE)


@dataclass(frozen=True)
class SkillRecord:
    skill_id: str
    owner_class: str
    hits: int
    max_level: int
    power_rate: float
    growth_rate: float
    consume_mp: float
    cooldown: float
    consume_ex_gauge: float = 0.0
    projectile_rates: tuple[float, ...] = ()
    untrusted_projectile: bool = False
    is_basic_attack: bool | None = None

    def max_level_base_rate(self) -> float:
        return (self.power_rate + (self.max_level - 1) * self.growth_rate) / 100.0

    def is_basic(self) -> bool:
        if self.is_basic_attack is not None:
            return self.is_basic_attack
        return bool(BASIC_SKILL_RE.search(self.skill_id))

    def is_ex_or_awakening(self) -> bool:
        return self.consume_ex_gauge > 0.0 or bool(AWAKEN_EX_RE.search(self.skill_id))


def decode_xml_bytes(raw: bytes) -> str:
    if raw.startswith(b"\xff\xfe"):
        return raw[2:].decode("utf-16le")
    if raw.startswith(b"\xfe\xff"):
        return raw[2:].decode("utf-16be")
    if raw.startswith(b"\xef\xbb\xbf"):
        return raw[3:].decode("utf-8")
    return raw.decode("utf-8")


def _load_xml_root(path: Path) -> ET.Element:
    text = decode_xml_bytes(path.read_bytes())
    start = text.find("<")
    return ET.fromstring(text[start:] if start > 0 else text)


def _direct_child_val(elem: ET.Element, tag: str, default: str = "") -> str:
    for child in elem:
        if child.tag == tag:
            return child.attrib.get("value", default).strip()
    return default


def _parse_float(raw: str, default: float = math.nan) -> float:
    if not raw:
        return default
    try:
        return float(raw)
    except ValueError:
        return default


def _resolve_manifest_files(database: Path, manifest_name: str, list_tag: str, folder: str) -> list[Path]:
    manifest = database / manifest_name
    if not manifest.is_file():
        legacy_dir = database / folder
        return sorted(legacy_dir.rglob("*.xml")) if legacy_dir.is_dir() else []
    root = _load_xml_root(manifest)
    items = [item for node in root if node.tag == list_tag for item in node if item.tag == "item"]
    files: list[Path] = []
    seen: set[Path] = set()
    for item in items:
        if item.attrib.get("type") != "resource":
            continue
        raw_val = item.attrib.get("value", "").split("|", 1)[0].strip()
        candidate = (database / raw_val.removeprefix("/Database/").lstrip("/")).resolve()
        if candidate.is_file() and candidate not in seen:
            seen.add(candidate)
            files.append(candidate)
    return files


def _collect_projectile_item(
    item: ET.Element, max_proj_rate: float, rates_map: dict[str, list[float]], untrusted: set[str]
) -> None:
    if not item.attrib.get("type", "").endswith("::Projectile"):
        return
    proj_id = _direct_child_val(item, "Id")
    proj_type = _direct_child_val(item, "Type")
    if not proj_id or (proj_type and proj_type != "ATTACK") or "_Imprinting_" in f"_{proj_id}_":
        return
    skill_ids_elem = next((c for c in item if c.tag == "SkillIds"), None)
    if skill_ids_elem is None:
        return
    matched = [skill_ids_elem.attrib.get("value", "").strip()]
    matched.extend(c.attrib.get("value", "").strip() for c in skill_ids_elem if c.tag == "item")
    rate = _parse_float(_direct_child_val(item, "AttackPowerRate"))
    invalid = not math.isfinite(rate) or rate <= 0.0 or rate > max_proj_rate
    for sid in [m for m in matched if m]:
        rates_map.setdefault(sid, []).append(rate)
        if invalid:
            untrusted.add(sid)


def _load_projectiles(resource_root: Path, max_proj_rate: float) -> tuple[dict[str, list[float]], set[str]]:
    database = resource_root / "Common/Database"
    files = _resolve_manifest_files(database, "ProjectileList.xml", "ProjectileList", "Projectile")
    rates_map: dict[str, list[float]] = {}
    untrusted: set[str] = set()
    for xml_path in files:
        for item in _load_xml_root(xml_path).iter("item"):
            _collect_projectile_item(item, max_proj_rate, rates_map, untrusted)
    return rates_map, untrusted


def _parse_skill_item(
    item: ET.Element, proj_rates: dict[str, list[float]], untrusted_set: set[str]
) -> SkillRecord | None:
    if _direct_child_val(item, "SkillType") != "ACTIVE":
        return None
    skill_id = _direct_child_val(item, "Id")
    detail = next((c for c in item if c.tag == "SkillDetailInfo"), None)
    if not skill_id or detail is None:
        return None
    hits_raw = _parse_float(_direct_child_val(detail, "AttackNum"))
    power = _parse_float(_direct_child_val(detail, "AttackPowerRate"))
    if not (math.isfinite(hits_raw) and math.isfinite(power) and hits_raw >= 1 and power > 0):
        return None
    max_lv_raw = _parse_float(_direct_child_val(detail, "MaxLevel"), 1.0)
    growth = _parse_float(_direct_child_val(detail, "AttackPowerRatePerLevel"), 0.0)
    mp = _parse_float(_direct_child_val(detail, "ConsumeMp"), 0.0)
    cd_str = _direct_child_val(detail, "Cooldown") or _direct_child_val(detail, "CoolTime")
    cooldown = _parse_float(cd_str, 0.0)
    ex_gauge = _parse_float(_direct_child_val(detail, "ConsumeDeadlyGauge"), 0.0)
    return SkillRecord(
        skill_id=skill_id,
        owner_class=_direct_child_val(item, "OwnerClassType") or "UNASSIGNED",
        hits=int(hits_raw),
        max_level=max(1, int(max_lv_raw)),
        power_rate=power,
        growth_rate=max(0.0, growth) if math.isfinite(growth) else 0.0,
        consume_mp=max(0.0, mp) if math.isfinite(mp) else 0.0,
        cooldown=cooldown if math.isfinite(cooldown) else 0.0,
        consume_ex_gauge=max(0.0, ex_gauge) if math.isfinite(ex_gauge) else 0.0,
        projectile_rates=tuple(proj_rates.get(skill_id, ())),
        untrusted_projectile=skill_id in untrusted_set,
    )


def load_xml_skills(resource_root: Path, max_projectile_rate: float) -> list[SkillRecord]:
    database = resource_root / "Common/Database"
    proj_rates, untrusted_set = _load_projectiles(resource_root, max_projectile_rate)
    skill_files = _resolve_manifest_files(database, "SkillList.xml", "SkillList", "Skill")
    records: list[SkillRecord] = []
    for xml_path in skill_files:
        root = _load_xml_root(xml_path)
        items = [item for node in root if node.tag == "Skills" for item in node if item.tag == "item"]
        for item in items:
            rec = _parse_skill_item(item, proj_rates, untrusted_set)
            if rec is not None:
                records.append(rec)
    return records
