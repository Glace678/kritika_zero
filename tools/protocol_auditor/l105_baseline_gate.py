# 【模块职责】聚合 5 套 L105 静态扫描器并实现单文件 ABI 基线清单与棘轮差分门禁。
# 【上游入口与下游输出】被 l105_struct_alignment_checker CLI 调用，输出基线 JSON 与门禁差分报告。
# 【线程模型与不变量】只读扫描协议源码与 XML Schema；键与指纹严格行号无关，损坏基线显式报错退出。
# 【安全修改指南】修改后运行 python3 -m unittest tools/protocol_auditor/test_l105_baseline_gate.py -v。

from __future__ import annotations

from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import time
from typing import Any

_AUDITOR_DIR = str(Path(__file__).resolve().parent)
if _AUDITOR_DIR not in sys.path:
    sys.path.insert(0, _AUDITOR_DIR)

import l105_auditor  # noqa: E402
from l105_float_hazard_audit import MethodScope, extract_method_scopes, mask_java_source  # noqa: E402
import l105_struct_alignment_checker as l105_main  # noqa: E402
import l105_struct_alignment_checker_pr1452 as l105_pr1452  # noqa: E402
import l105_struct_alignment_checker_pr1453 as l105_pr1453  # noqa: E402
import l105_struct_alignment_checker_pr1456 as l105_pr1456  # noqa: E402

BASELINE_SCHEMA_VERSION = "1.0"
SUPPORTED_SCHEMA_VERSIONS = frozenset({BASELINE_SCHEMA_VERSION})
REQUIRED_BASELINE_KEYS = frozenset(
    {
        "schema_version",
        "baseline_commit",
        "xray_layout_hashes",
        "legacy_hazards",
        "opaque_unproven_slots",
        "primitive_divergences",
        "known_scanner_false_positives",
    }
)
XRAY_GROUPS = ("xml_protocols", "nested_objects", "scalar_protocols")

_PROTOCOL_REL = Path("server-source/src/main/java/org/jfzr/protocol")
_XML_SCHEMA_REL = Path("server-source/src/main/resources/native_structured_schema.xml")
_ROLE_CODEC_REL = _PROTOCOL_REL / "RolePlayerInfoNativeCodec.java"
_WS_RE = re.compile(r"\s+")
_KNOWN_FP_P12_FILE = "server-source/src/main/java/org/jfzr/protocol/P12ValueFields.java"
_KNOWN_FP_NATIVE_WIRE_FILE = "server-source/src/main/java/org/jfzr/protocol/NativeWireCodec.java"


class BaselineFormatError(ValueError):
    """基线文件缺失、损坏或 Schema 不合法时抛出，对应 CLI 退出码 2。"""


def _sha256_prefix(text: str, length: int = 16) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:length]


def _normalize_snippet(snippet: str) -> str:
    return _WS_RE.sub(" ", snippet.strip())


def _to_repo_rel(path: Path, repo_root: Path) -> str:
    try:
        return path.resolve().relative_to(repo_root.resolve()).as_posix()
    except ValueError:
        return path.as_posix()


def _resolve_git_commit(repo_root: Path) -> str:
    try:
        proc = subprocess.run(
            ["git", "-C", str(repo_root), "rev-parse", "HEAD"],
            capture_output=True,
            text=True,
            check=False,
        )
    except OSError:
        return "unknown"
    commit = proc.stdout.strip()
    return commit if proc.returncode == 0 and commit else "unknown"


class _JavaSourceCache:
    """按文件缓存源码行与方法作用域，避免重复读取与词法掩码。"""

    def __init__(self, repo_root: Path) -> None:
        self._repo_root = repo_root
        self._lines: dict[str, list[str]] = {}
        self._scopes: dict[str, list[MethodScope]] = {}

    def _load(self, rel_file: str) -> None:
        if rel_file in self._lines:
            return
        full_path = self._repo_root / rel_file
        if not full_path.is_file():
            self._lines[rel_file] = []
            self._scopes[rel_file] = []
            return
        source = full_path.read_text(encoding="utf-8")
        self._lines[rel_file] = source.splitlines()
        self._scopes[rel_file] = extract_method_scopes(mask_java_source(source))

    def line_text(self, rel_file: str, line_no: int) -> str:
        self._load(rel_file)
        lines = self._lines[rel_file]
        return lines[line_no - 1] if 1 <= line_no <= len(lines) else ""

    def method_at(self, rel_file: str, line_no: int) -> str:
        self._load(rel_file)
        for scope in self._scopes[rel_file]:
            if scope.start_line <= line_no <= scope.end_line:
                return scope.name
        return "<module>"


def _extract_xray_hashes(main_report: dict[str, Any]) -> dict[str, dict[str, str]]:
    xray_cards = main_report.get("xray_cards", {})
    return {
        group: dict(
            sorted((str(c["id"]), str(c["wire_layout_sha256"])) for c in xray_cards.get(group, []))
        )
        for group in XRAY_GROUPS
    }


def _collect_main_hazards(
    main_report: dict[str, Any], hazard_counts: Counter[tuple[str, str, str, str]]
) -> None:
    findings = (
        *main_report.get("schema_cross_check_findings", []),
        *main_report.get("java_static_audit", {}).get("findings", []),
    )
    for item in findings:
        rule_id = str(item.get("rule_id", "L105-MAIN"))
        location = str(item.get("location", ""))
        category = str(item.get("category", ""))
        fp = _sha256_prefix(f"{category}|{_normalize_snippet(str(item.get('message', '')))}")
        hazard_counts[(rule_id, location, category, fp)] += 1


def _collect_auditor_hazards(
    protocol_dir: Path,
    repo_root: Path,
    cache: _JavaSourceCache,
    hazard_counts: Counter[tuple[str, str, str, str]],
) -> None:
    aud_report = l105_auditor.audit_path(protocol_dir)
    all_items = (
        *aud_report.bb_numeric_be,
        *aud_report.magic_skips,
        *aud_report.signed_shift_byte_extract,
    )
    for item in all_items:
        rel_file = _to_repo_rel(protocol_dir / item.file, repo_root)
        symbol = cache.method_at(rel_file, item.line)
        fp = _sha256_prefix(_normalize_snippet(item.snippet))
        hazard_counts[(item.rule_id, rel_file, symbol, fp)] += 1


def _collect_pr1452_items(
    repo_root: Path,
    hazard_counts: Counter[tuple[str, str, str, str]],
    opaque_counts: Counter[tuple[int, str, str, str]],
) -> None:
    role_codec = repo_root / _ROLE_CODEC_REL
    report = l105_pr1452.audit_schema(
        schema_path=repo_root / _XML_SCHEMA_REL,
        role_codec_path=role_codec if role_codec.is_file() else None,
    )
    xml_rel = _XML_SCHEMA_REL.as_posix()
    for drift in report.get("typetag_drift", []):
        symbol = f"opcode:{drift['opcode']}:{drift['field_path']}"
        payload = f"{drift['native_type']}|{drift['xml_type_tag']}|{drift['expected_hash16']}"
        hazard_counts[("L105-TYPETAG-DRIFT", xml_rel, symbol, _sha256_prefix(payload))] += 1
    for slot in report.get("opaque_unproven_slots", {}).get("slots", []):
        key = (
            int(slot["opcode"]),
            str(slot["field_path"]),
            str(slot["native_type"]),
            str(slot["reason_category"]),
        )
        opaque_counts[key] += 1


def _collect_pr1453_hazards(
    protocol_dir: Path,
    repo_root: Path,
    cache: _JavaSourceCache,
    hazard_counts: Counter[tuple[str, str, str, str]],
    fp_counts: Counter[tuple[str, str, str, str, str]],
) -> None:
    report = l105_pr1453.run_l105_audit(target_dir=protocol_dir, repo_root=repo_root)
    for item in report.get("float_hazards", {}).get("findings", []):
        rule_id, rel_file, symbol = str(item["risk_type"]), str(item["file"]), str(item["method"])
        line_text = _normalize_snippet(cache.line_text(rel_file, int(item["line"])))
        fp = _sha256_prefix(f"{item['api']}|{line_text}")
        if (
            rule_id == "UNVALIDATED_FLOAT_BITS"
            and rel_file == _KNOWN_FP_P12_FILE
            and symbol == "readVec"
        ):
            reason = "Known scanner FP: P12ValueFields.readVec validates via requireFiniteFloat"
            fp_counts[(rule_id, rel_file, symbol, fp, reason)] += 1
        else:
            hazard_counts[(rule_id, rel_file, symbol, fp)] += 1


def _is_known_bool8_fp(divergence: dict[str, Any]) -> bool:
    if divergence.get("dimension") != "bool8_value_range":
        return False
    outliers = [loc for loc in divergence.get("locations", []) if str(loc.get("value")) != "0..1"]
    return bool(outliers) and all(
        str(loc.get("file")) == _KNOWN_FP_NATIVE_WIRE_FILE
        and str(loc.get("method")) == "bool8"
        and str(loc.get("value")) == "0..255"
        for loc in outliers
    )


def _collect_pr1456_divergences(
    protocol_dir: Path, repo_root: Path, fp_counts: Counter[tuple[str, str, str, str, str]]
) -> list[dict[str, Any]]:
    report = l105_pr1456.run_audit(protocol_dir=protocol_dir, repo_root=repo_root)
    divergences: list[dict[str, Any]] = []
    for div in report.get("divergences", []):
        if _is_known_bool8_fp(div):
            reason = "Known scanner FP: NativeWireCodec.bool8 misclassified as 0..255"
            fp = _sha256_prefix("bool8_value_range|0..255")
            fp_counts[("L105-PRIMITIVE-DIVERGENCE", _KNOWN_FP_NATIVE_WIRE_FILE, "bool8", fp, reason)] += 1
            continue
        loc_counter: Counter[tuple[str, str, str]] = Counter(
            (str(loc["file"]), str(loc["method"]), str(loc["value"]))
            for loc in div.get("locations", [])
        )
        sorted_locs = [
            {"file": f, "symbol": s, "value": v, "count": c}
            for (f, s, v), c in sorted(loc_counter.items())
        ]
        distinct_values = sorted(str(v) for v in div.get("distinct_values", []))
        canonical = json.dumps(
            {"dimension": str(div["dimension"]), "distinct_values": distinct_values, "locations": sorted_locs},
            sort_keys=True,
        )
        divergences.append(
            {
                "dimension": str(div["dimension"]),
                "distinct_values": distinct_values,
                "fingerprint": _sha256_prefix(canonical),
                "locations": sorted_locs,
            }
        )
    divergences.sort(key=lambda item: item["dimension"])
    return divergences


def collect_current_snapshot(repo_root: Path) -> dict[str, Any]:
    """进程内聚合执行全部 5 套 L105 扫描器，返回确定性排序的当前快照。"""
    resolved_root = repo_root.resolve()
    protocol_dir = resolved_root / _PROTOCOL_REL
    cache = _JavaSourceCache(resolved_root)
    hazard_counts: Counter[tuple[str, str, str, str]] = Counter()
    opaque_counts: Counter[tuple[int, str, str, str]] = Counter()
    fp_counts: Counter[tuple[str, str, str, str, str]] = Counter()

    main_report = l105_main.run_repository_audit(resolved_root)
    _collect_main_hazards(main_report, hazard_counts)
    _collect_auditor_hazards(protocol_dir, resolved_root, cache, hazard_counts)
    _collect_pr1452_items(resolved_root, hazard_counts, opaque_counts)
    _collect_pr1453_hazards(protocol_dir, resolved_root, cache, hazard_counts, fp_counts)
    primitive_divs = _collect_pr1456_divergences(protocol_dir, resolved_root, fp_counts)

    return {
        "schema_version": BASELINE_SCHEMA_VERSION,
        "baseline_commit": _resolve_git_commit(resolved_root),
        "xray_layout_hashes": _extract_xray_hashes(main_report),
        "legacy_hazards": [
            {"rule_id": r, "file": f, "symbol": s, "fingerprint": fp, "count": c}
            for (r, f, s, fp), c in sorted(hazard_counts.items())
        ],
        "opaque_unproven_slots": [
            {"opcode": op, "field_path": p, "native_type": t, "reason_category": cat, "count": c}
            for (op, p, t, cat), c in sorted(opaque_counts.items())
        ],
        "primitive_divergences": primitive_divs,
        "known_scanner_false_positives": [
            {"rule_id": r, "file": f, "symbol": s, "fingerprint": fp, "count": c, "reason": reason}
            for (r, f, s, fp, reason), c in sorted(fp_counts.items())
        ],
    }


def load_baseline(baseline_path: Path) -> dict[str, Any]:
    """加载并严格校验单文件 ABI 基线清单，任何格式错误均抛出 BaselineFormatError。"""
    if not baseline_path.is_file():
        raise BaselineFormatError(f"Baseline file does not exist: {baseline_path}")
    try:
        raw = json.loads(baseline_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise BaselineFormatError(f"Failed to parse baseline JSON ({baseline_path}): {exc}") from exc
    if not isinstance(raw, dict):
        raise BaselineFormatError("Baseline JSON root must be an object.")
    missing = sorted(REQUIRED_BASELINE_KEYS - set(raw.keys()))
    if missing:
        raise BaselineFormatError(f"Baseline missing required top-level keys: {', '.join(missing)}")
    if raw.get("schema_version") not in SUPPORTED_SCHEMA_VERSIONS:
        raise BaselineFormatError(f"Unsupported baseline schema_version: {raw.get('schema_version')!r}")
    _validate_baseline_sections(raw)
    return raw


def _validate_baseline_sections(raw: dict[str, Any]) -> None:
    xray = raw.get("xray_layout_hashes")
    if not isinstance(xray, dict):
        raise BaselineFormatError("Baseline 'xray_layout_hashes' must be an object.")
    for group in XRAY_GROUPS:
        if not isinstance(xray.get(group), dict):
            raise BaselineFormatError(f"Baseline 'xray_layout_hashes.{group}' must be an object.")
    for key in ("legacy_hazards", "opaque_unproven_slots", "primitive_divergences", "known_scanner_false_positives"):
        if not isinstance(raw.get(key), list):
            raise BaselineFormatError(f"Baseline '{key}' must be a list.")


def _diff_multiset(
    current: list[dict[str, Any]], baseline: list[dict[str, Any]], key_fields: tuple[str, ...]
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    cur_map = {tuple(item[k] for k in key_fields): int(item.get("count", 1)) for item in current}
    base_map = {tuple(item[k] for k in key_fields): int(item.get("count", 1)) for item in baseline}
    added: list[dict[str, Any]] = []
    resolved: list[dict[str, Any]] = []
    for key in sorted(set(cur_map) | set(base_map)):
        cur_c, base_c = cur_map.get(key, 0), base_map.get(key, 0)
        if cur_c == base_c:
            continue
        entry = {
            **dict(zip(key_fields, key)),
            "baseline_count": base_c,
            "current_count": cur_c,
            "delta": abs(cur_c - base_c),
        }
        (added if cur_c > base_c else resolved).append(entry)
    return added, resolved


def _diff_xray_hashes(
    cur_xray: dict[str, dict[str, str]], base_xray: dict[str, dict[str, str]]
) -> tuple[list[dict[str, Any]], list[dict[str, Any]], list[dict[str, Any]]]:
    drifts: list[dict[str, Any]] = []
    missing: list[dict[str, Any]] = []
    added: list[dict[str, Any]] = []
    for group in XRAY_GROUPS:
        cur_map, base_map = cur_xray.get(group, {}), base_xray.get(group, {})
        for entity_id in sorted(set(cur_map) | set(base_map)):
            if entity_id not in cur_map:
                missing.append({"group": group, "entity_id": entity_id, "baseline_sha256": base_map[entity_id]})
            elif entity_id not in base_map:
                added.append({"group": group, "entity_id": entity_id, "current_sha256": cur_map[entity_id]})
            elif cur_map[entity_id] != base_map[entity_id]:
                drifts.append(
                    {
                        "group": group,
                        "entity_id": entity_id,
                        "baseline_sha256": base_map[entity_id],
                        "current_sha256": cur_map[entity_id],
                    }
                )
    return drifts, missing, added


def _diff_primitive_divergences(
    current: list[dict[str, Any]], baseline: list[dict[str, Any]]
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    cur_by_dim = {item["dimension"]: item for item in current}
    base_by_dim = {item["dimension"]: item for item in baseline}
    regressions: list[dict[str, Any]] = []
    resolved: list[dict[str, Any]] = []
    for dim in sorted(set(cur_by_dim) | set(base_by_dim)):
        cur_item, base_item = cur_by_dim.get(dim), base_by_dim.get(dim)
        if base_item is None and cur_item is not None:
            regressions.append({"dimension": dim, "reason": "new_divergence_dimension", "current": cur_item})
        elif cur_item is None and base_item is not None:
            resolved.append({"category": "primitive_divergence", "dimension": dim, "reason": "dimension_resolved"})
        elif cur_item is not None and base_item is not None:
            _compare_divergence_entry(dim, cur_item, base_item, regressions, resolved)
    return regressions, resolved


def _compare_divergence_entry(
    dim: str,
    cur_item: dict[str, Any],
    base_item: dict[str, Any],
    regressions: list[dict[str, Any]],
    resolved: list[dict[str, Any]],
) -> None:
    new_vals = sorted(set(cur_item["distinct_values"]) - set(base_item["distinct_values"]))
    removed_vals = sorted(set(base_item["distinct_values"]) - set(cur_item["distinct_values"]))
    added_locs, removed_locs = _diff_multiset(
        cur_item.get("locations", []), base_item.get("locations", []), ("file", "symbol", "value")
    )
    if new_vals or added_locs:
        regressions.append(
            {"dimension": dim, "reason": "expanded_divergence", "new_distinct_values": new_vals, "new_locations": added_locs}
        )
    elif removed_vals or removed_locs:
        resolved.append(
            {"category": "primitive_divergence", "dimension": dim, "removed_distinct_values": removed_vals, "removed_locations": removed_locs}
        )


def diff_against_baseline(snapshot: dict[str, Any], baseline: dict[str, Any]) -> dict[str, Any]:
    """将当前快照与基线做多重集和布局哈希差分。"""
    hazard_keys = ("rule_id", "file", "symbol", "fingerprint")
    opaque_keys = ("opcode", "field_path", "native_type", "reason_category")
    new_findings, resolved_hazards = _diff_multiset(snapshot["legacy_hazards"], baseline["legacy_hazards"], hazard_keys)
    new_fp, resolved_fps = _diff_multiset(
        snapshot["known_scanner_false_positives"], baseline["known_scanner_false_positives"], hazard_keys
    )
    new_findings.extend(new_fp)
    new_opaque, resolved_opaque = _diff_multiset(
        snapshot["opaque_unproven_slots"], baseline["opaque_unproven_slots"], opaque_keys
    )
    new_divs, resolved_divs = _diff_primitive_divergences(
        snapshot["primitive_divergences"], baseline["primitive_divergences"]
    )
    drifts, missing_xray, new_xray = _diff_xray_hashes(
        snapshot["xray_layout_hashes"], baseline["xray_layout_hashes"]
    )
    resolved_legacy = [
        *({"category": "legacy_hazard", **i} for i in resolved_hazards),
        *({"category": "opaque_unproven_slot", **i} for i in resolved_opaque),
        *resolved_divs,
    ]
    return {
        "new_findings": new_findings,
        "new_opaque_slots": new_opaque,
        "new_primitive_divergences": new_divs,
        "layout_hash_drifts": drifts,
        "missing_xray_entities": missing_xray,
        "new_xray_entities": new_xray,
        "resolved_legacy_items": resolved_legacy,
        "resolved_false_positives": resolved_fps,
    }


def _has_regressions(diff: dict[str, Any]) -> bool:
    return any(
        diff[k]
        for k in ("new_findings", "new_opaque_slots", "new_primitive_divergences", "layout_hash_drifts", "missing_xray_entities")
    )


def _build_gate_report(
    snapshot: dict[str, Any],
    baseline_path: Path,
    baseline_commit: str,
    diff: dict[str, Any],
    passed: bool,
    elapsed_ms: float,
) -> dict[str, Any]:
    xray = snapshot["xray_layout_hashes"]
    summary = {
        "xml_protocols": len(xray["xml_protocols"]),
        "nested_objects": len(xray["nested_objects"]),
        "scalar_protocols": len(xray["scalar_protocols"]),
        "legacy_hazards": sum(int(i["count"]) for i in snapshot["legacy_hazards"]),
        "opaque_unproven_slots": sum(int(i["count"]) for i in snapshot["opaque_unproven_slots"]),
        "primitive_divergences": len(snapshot["primitive_divergences"]),
        "known_scanner_false_positives": sum(int(i["count"]) for i in snapshot["known_scanner_false_positives"]),
        "new_findings": len(diff["new_findings"]),
        "new_opaque_slots": len(diff["new_opaque_slots"]),
        "new_primitive_divergences": len(diff["new_primitive_divergences"]),
        "layout_hash_drifts": len(diff["layout_hash_drifts"]),
        "missing_xray_entities": len(diff["missing_xray_entities"]),
        "resolved_legacy_items": len(diff["resolved_legacy_items"]),
        "elapsed_ms": elapsed_ms,
    }
    return {
        "tool": "l105_baseline_gate",
        "schema_version": BASELINE_SCHEMA_VERSION,
        "baseline_path": baseline_path.as_posix(),
        "baseline_commit": baseline_commit,
        "current_commit": snapshot["baseline_commit"],
        "passed": passed,
        "elapsed_ms": elapsed_ms,
        "summary": summary,
        **diff,
    }


def run_baseline_check(
    repo_root: Path, baseline_path: Path, strict_ratchet: bool = False
) -> tuple[int, dict[str, Any]]:
    """执行基线差分门禁，返回 (exit_code, report)。基线损坏抛出 BaselineFormatError。"""
    t0 = time.perf_counter()
    baseline = load_baseline(baseline_path)
    snapshot = collect_current_snapshot(repo_root)
    diff = diff_against_baseline(snapshot, baseline)
    failed = _has_regressions(diff) or (strict_ratchet and bool(diff["resolved_legacy_items"]))
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)
    report = _build_gate_report(snapshot, baseline_path, str(baseline["baseline_commit"]), diff, not failed, elapsed_ms)
    return (1 if failed else 0), report


def run_baseline_update(
    repo_root: Path, baseline_path: Path, allow_expansion: bool = False
) -> tuple[int, dict[str, Any]]:
    """更新单文件基线；默认仅允许棘轮收紧，扩张需显式传 allow_expansion=True。"""
    t0 = time.perf_counter()
    snapshot = collect_current_snapshot(repo_root)
    if baseline_path.is_file():
        existing = load_baseline(baseline_path)
        diff = diff_against_baseline(snapshot, existing)
        if _has_regressions(diff) and not allow_expansion:
            elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)
            report = _build_gate_report(snapshot, baseline_path, str(existing["baseline_commit"]), diff, False, elapsed_ms)
            return 1, report
    elif not allow_expansion:
        raise BaselineFormatError(f"Baseline file does not exist ({baseline_path}); pass --allow-baseline-expansion to create.")
    else:
        diff = diff_against_baseline(snapshot, snapshot)

    baseline_path.parent.mkdir(parents=True, exist_ok=True)
    baseline_path.write_text(json.dumps(snapshot, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)
    report = _build_gate_report(snapshot, baseline_path, str(snapshot["baseline_commit"]), diff, True, elapsed_ms)
    return 0, report


def format_gate_summary(report: dict[str, Any]) -> str:
    """格式化单行摘要与差异明细供 CLI 标准输出展示。"""
    s = report["summary"]
    status = "PASS" if report["passed"] else "FAIL"
    lines = [
        f"[L105-GATE] status={status} xml_protocols={s['xml_protocols']} "
        f"nested_objects={s['nested_objects']} scalar_protocols={s['scalar_protocols']} "
        f"legacy_hazards={s['legacy_hazards']} opaque_unproven_slots={s['opaque_unproven_slots']} "
        f"primitive_divergences={s['primitive_divergences']} known_fp={s['known_scanner_false_positives']} "
        f"new_findings={s['new_findings']} new_opaque_slots={s['new_opaque_slots']} "
        f"new_primitive_divergences={s['new_primitive_divergences']} layout_hash_drifts={s['layout_hash_drifts']} "
        f"missing_xray_entities={s['missing_xray_entities']} resolved_legacy_items={s['resolved_legacy_items']} "
        f"elapsed_ms={s['elapsed_ms']}"
    ]
    for item in report["new_findings"]:
        lines.append(
            f"  [NEW-FINDING] {item['rule_id']} {item['file']}::{item['symbol']} "
            f"fp={item['fingerprint']} ({item['baseline_count']}->{item['current_count']})"
        )
    for item in report["new_opaque_slots"]:
        lines.append(f"  [NEW-OPAQUE] opcode={item['opcode']} {item['field_path']} type={item['native_type']} reason={item['reason_category']}")
    for item in report["new_primitive_divergences"]:
        lines.append(f"  [NEW-DIVERGENCE] {item['dimension']} ({item['reason']})")
    for item in report["layout_hash_drifts"]:
        lines.append(f"  [LAYOUT-DRIFT] {item['group']} {item['entity_id']} {item['baseline_sha256'][:12]}->{item['current_sha256'][:12]}")
    for item in report["missing_xray_entities"]:
        lines.append(f"  [MISSING-XRAY] {item['group']} {item['entity_id']}")
    for item in report["resolved_legacy_items"]:
        lines.append(f"  [RATCHET-RESOLVED] {json.dumps(item, ensure_ascii=False)}")
    return "\n".join(lines)
