# 【模块职责】内置 opcodes.csv 16 位哈希碰撞分组、OpcodeRegistry 方向/域隔离静态检查与 P12/Phase9 改号核验。
# 【上游入口与下游输出】读取 opcodes.csv、OpcodeRegistry.java、P12BinaryWireCodec.java、p12_wire_schemas.tsv 与 Phase9Wire.java，输出 JSON/Markdown 审计报告。
# 【线程模型与不变量】纯只读静态分析；不修改任何仓库源码或资源文件，注释剥离保持原始行号不变。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整规则后运行 python3 -m unittest discover -s tools/protocol_auditor -p "l103_*_test.py" -v。

from __future__ import annotations

import argparse
from collections import defaultdict
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re
import sys
from typing import Any

DEFAULT_OPCODES_REL = Path("server-source/src/main/resources/opcodes.csv")
DEFAULT_REGISTRY_REL = Path("server-source/src/main/java/org/jfzr/protocol/OpcodeRegistry.java")
DEFAULT_P12_CODEC_REL = Path("server-source/src/main/java/org/jfzr/protocol/P12BinaryWireCodec.java")
DEFAULT_P12_SCHEMAS_REL = Path("server-source/src/main/resources/p12_wire_schemas.tsv")
DEFAULT_PHASE9_WIRE_REL = Path("server-source/src/main/java/org/jfzr/protocol/Phase9Wire.java")
DEFAULT_TEMPLATE_NAME = "l103_collision_report_template.md"

SPLIT_RE = re.compile(r"\bString\s*\[\s*\]\s*(\w+)\s*=\s*\w+\.split\s*\(\s*\",\"")
BY_ID_PUT_RE = re.compile(r"\bbyId\.put\s*\(")
DIRECTION_MAP_RE = re.compile(
    r"\b(byDirectionAndId|byDirection|directionById|c2sById|s2cById)\b"
    r"|Map\s*<\s*(?:String|Direction)\s*,\s*Map\s*<\s*Integer"
)
P12_ROUTE_TABLE_RE = re.compile(r"\bRouteSchema\s*\[\s*\]\s*ROUTE_TABLE\b")
PHASE9_TABLE_RE = re.compile(r"\bShape\s*\[\s*\]\s*BY_OPCODE\b")
PHASE9_ADD_RE = re.compile(
    r'add\s*\(\s*(0x[0-9A-Fa-f]+|\d+)\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]*)"\s*,\s*(0x[0-9A-Fa-f]+|\d+)\s*\)'
)


@dataclass(frozen=True)
class OpcodeEntry:
    line: int
    opcode: int
    opcode_hex: str
    name: str
    direction: str
    status: str
    system: str
    short_name: str


def _extract_system_and_short(full_name: str) -> tuple[str, str]:
    parts = [p for p in full_name.split("::") if p]
    if len(parts) >= 2:
        return parts[-2], parts[-1]
    return "(Root)", (parts[0] if parts else full_name)


def _normalize_system(system: str) -> str:
    lower = system.strip().lower()
    return lower[:-6] if lower.endswith("system") else lower


def _strip_java_comments_keep_lines(source: str) -> str:
    def _replace(match: re.Match[str]) -> str:
        text = match.group(0)
        if text.startswith('"'):
            return text
        return "\n" * text.count("\n")

    pattern = re.compile(r'"(?:\\.|[^"\\])*"|//[^\n]*|/\*[\s\S]*?\*/')
    return pattern.sub(_replace, source)


def _classify_directions(directions: list[str]) -> str:
    unique = set(d.upper() for d in directions if d)
    if unique == {"C2S"}:
        return "C2S_vs_C2S"
    if unique == {"S2C"}:
        return "S2C_vs_S2C"
    if "C2S" in unique and "S2C" in unique:
        return "C2S_vs_S2C"
    return "OTHER"


def parse_opcodes_csv(csv_path: Path) -> tuple[list[OpcodeEntry], int]:
    entries: list[OpcodeEntry] = []
    tbd_count = 0
    lines = csv_path.read_text(encoding="utf-8").splitlines()
    for lineno, raw in enumerate(lines, start=1):
        row = raw.strip()
        if not row or row.startswith("#"):
            continue
        fields = row.split(",", 4)
        if len(fields) < 2 or not fields[1].strip():
            raise ValueError(f"Missing opcode name at {csv_path}:{lineno}")
        op_text = fields[0].strip()
        if not op_text or op_text.upper() == "TBD":
            tbd_count += 1
            continue
        opcode = int(op_text, 0)
        if opcode < 0 or opcode > 0xFFFF:
            raise ValueError(f"Opcode out of 16-bit range at {csv_path}:{lineno}: {op_text}")
        name = fields[1].strip()
        direction = fields[2].strip() if len(fields) > 2 else ""
        status = fields[3].strip() if len(fields) > 3 else ""
        system, short_name = _extract_system_and_short(name)
        entries.append(
            OpcodeEntry(lineno, opcode, f"0x{opcode:04X}", name, direction, status, system, short_name)
        )
    return entries, tbd_count


def analyze_opcode_collisions(entries: list[OpcodeEntry], tbd_entries: int = 0) -> dict[str, Any]:
    grouped: dict[int, list[OpcodeEntry]] = defaultdict(list)
    for entry in entries:
        grouped[entry.opcode].append(entry)

    by_type = {"C2S_vs_C2S": 0, "C2S_vs_S2C": 0, "S2C_vs_S2C": 0}
    collisions: list[dict[str, Any]] = []
    for opcode in sorted(grouped):
        group = grouped[opcode]
        if len(group) < 2:
            continue
        ctype = _classify_directions([e.direction for e in group])
        by_type[ctype] = by_type.get(ctype, 0) + 1
        collisions.append(
            {
                "opcode": opcode,
                "opcode_hex": f"0x{opcode:04X}",
                "collision_type": ctype,
                "affected_systems": sorted({e.system for e in group}),
                "overwritten_names": [e.name for e in group[:-1]],
                "surviving_name": group[-1].name,
                "csv_lines": [e.line for e in group],
                "entries": [asdict(e) for e in group],
            }
        )

    return {
        "total_entries": len(entries),
        "tbd_entries": tbd_entries,
        "distinct_opcodes": len(grouped),
        "total_collisions": len(collisions),
        "by_type": by_type,
        "groups": collisions,
    }


def _find_statement_end_line(lines: list[str], start_line: int) -> int:
    for idx in range(start_line - 1, min(len(lines), start_line + 5)):
        if ";" in lines[idx]:
            return idx + 1
    return start_line


def _scan_registry_lines(lines: list[str]) -> tuple[int | None, str, list[int], list[int], list[tuple[int, int]]]:
    split_line: int | None = None
    split_var = "fields"
    direction_map_lines: list[int] = []
    by_id_put_spans: list[tuple[int, int]] = []

    for lineno, line in enumerate(lines, start=1):
        split_match = SPLIT_RE.search(line)
        if split_match and split_line is None:
            split_line = lineno
            split_var = split_match.group(1)
        if DIRECTION_MAP_RE.search(line):
            direction_map_lines.append(lineno)
        if BY_ID_PUT_RE.search(line):
            by_id_put_spans.append((lineno, _find_statement_end_line(lines, lineno)))

    dir_idx_re = re.compile(rf"\b{re.escape(split_var)}\s*\[\s*2\s*\]")
    direction_read_lines = [i for i, line in enumerate(lines, start=1) if dir_idx_re.search(line)]
    return split_line, split_var, direction_read_lines, direction_map_lines, by_id_put_spans


def audit_opcode_registry_isolation(
    registry_path: Path, collision_summary: dict[str, Any]
) -> dict[str, Any]:
    stripped = _strip_java_comments_keep_lines(registry_path.read_text(encoding="utf-8"))
    split_line, split_var, dir_lines, dir_map_lines, put_spans = _scan_registry_lines(stripped.splitlines())

    consumes_direction = bool(dir_lines)
    has_direction_map = bool(dir_map_lines)
    has_single_table_put = bool(put_spans)
    span_start = split_line or (put_spans[0][0] if put_spans else 1)
    span_end = put_spans[-1][1] if put_spans else span_start
    location = f"{registry_path.name}:L{span_start}-{span_end}"

    has_collisions = collision_summary["total_collisions"] > 0
    is_unisolated = has_collisions and (
        not consumes_direction or not has_direction_map or has_single_table_put
    )
    return {
        "source_file": str(registry_path),
        "source_location": location,
        "parse_split_line": split_line,
        "split_variable": split_var,
        "consumes_direction_field": consumes_direction,
        "direction_field_lines": dir_lines,
        "has_direction_isolated_map": has_direction_map,
        "direction_map_lines": dir_map_lines,
        "has_single_table_by_id_put": has_single_table_put,
        "by_id_put_spans": put_spans,
        "isolated": not is_unisolated,
        "defects": ["P1_UNISOLATED_OPCODE_COLLISION"] if is_unisolated else [],
    }


def _parse_p12_schemas(schemas_path: Path) -> list[dict[str, Any]]:
    records: list[dict[str, Any]] = []
    for lineno, raw in enumerate(schemas_path.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 6:
            continue
        c2s_op = int(cols[0].strip(), 0)
        records.append(
            {
                "table": "P12BinaryWireCodec",
                "file": schemas_path.name,
                "line": lineno,
                "opcode": c2s_op,
                "opcode_hex": f"0x{c2s_op:04X}",
                "system": cols[3].strip(),
                "system_key": _normalize_system(cols[3]),
                "message": cols[4].strip(),
            }
        )
    return records


def _parse_phase9_wire(phase9_path: Path) -> tuple[int | None, list[dict[str, Any]]]:
    stripped = _strip_java_comments_keep_lines(phase9_path.read_text(encoding="utf-8"))
    table_line: int | None = None
    records: list[dict[str, Any]] = []
    for lineno, line in enumerate(stripped.splitlines(), start=1):
        if table_line is None and PHASE9_TABLE_RE.search(line):
            table_line = lineno
        match = PHASE9_ADD_RE.search(line)
        if not match:
            continue
        op = int(match.group(1), 0)
        records.append(
            {
                "table": "Phase9Wire",
                "file": phase9_path.name,
                "line": lineno,
                "opcode": op,
                "opcode_hex": f"0x{op:04X}",
                "system": match.group(2),
                "system_key": _normalize_system(match.group(2)),
                "message": match.group(3),
            }
        )
    return table_line, records


def _find_line(path: Path, pattern: re.Pattern[str]) -> int | None:
    stripped = _strip_java_comments_keep_lines(path.read_text(encoding="utf-8"))
    for lineno, line in enumerate(stripped.splitlines(), start=1):
        if pattern.search(line):
            return lineno
    return None


def _match_wire_entry(entry: dict[str, Any], wire_records: list[dict[str, Any]]) -> list[dict[str, Any]]:
    target_sys = _normalize_system(entry["system"])
    target_msg = entry["short_name"]
    return [
        rec
        for rec in wire_records
        if rec["system_key"] == target_sys and rec["message"] == target_msg
    ]


def _build_wire_status_item(
    entry: dict[str, Any],
    canonical_hex: str,
    rec: dict[str, Any] | None = None,
    status: str = "unwired",
) -> dict[str, Any]:
    return {
        "system": entry["system"],
        "name": entry["name"],
        "short_name": entry["short_name"],
        "canonical_opcode_hex": canonical_hex,
        "table": rec["table"] if rec else "-",
        "wired_opcode_hex": rec["opcode_hex"] if rec else "-",
        "location": f"{rec['file']}:L{rec['line']}" if rec else "-",
        "status": status,
    }


def _audit_single_c2s_group(
    group: dict[str, Any], wire_records: list[dict[str, Any]]
) -> tuple[dict[str, Any], list[str]]:
    canonical_op = group["opcode"]
    entries_status: list[dict[str, Any]] = []
    wired_canonical: dict[str, int] = defaultdict(int)
    defects: list[str] = []

    for entry in group["entries"]:
        matches = _match_wire_entry(entry, wire_records)
        if not matches:
            entries_status.append(_build_wire_status_item(entry, group["opcode_hex"]))
            continue
        for rec in matches:
            is_remap = rec["opcode"] != canonical_op
            if is_remap:
                defects.append("P1_C2S_COLLISION_MANUAL_REMAP")
            else:
                wired_canonical[rec["table"]] += 1
            status = "manual_remap" if is_remap else "canonical"
            entries_status.append(_build_wire_status_item(entry, group["opcode_hex"], rec, status))

    colliding_tables = {table for table, count in wired_canonical.items() if count > 1}
    if colliding_tables:
        defects.append("P1_C2S_WIRE_TABLE_COLLISION")
        for item in entries_status:
            if item["table"] in colliding_tables and item["status"] == "canonical":
                item["status"] = "direct_wire_collision"

    return {"opcode": canonical_op, "opcode_hex": group["opcode_hex"], "entries": entries_status}, defects


def audit_c2s_wire_remapping(
    collision_summary: dict[str, Any],
    p12_codec_path: Path,
    p12_schemas_path: Path,
    phase9_wire_path: Path,
) -> dict[str, Any]:
    p12_table_line = _find_line(p12_codec_path, P12_ROUTE_TABLE_RE)
    phase9_table_line, phase9_records = _parse_phase9_wire(phase9_wire_path)
    wire_records = _parse_p12_schemas(p12_schemas_path) + phase9_records

    c2s_checks: list[dict[str, Any]] = []
    defects: list[str] = []
    for group in collision_summary["groups"]:
        if group["collision_type"] != "C2S_vs_C2S":
            continue
        check_entry, group_defects = _audit_single_c2s_group(group, wire_records)
        c2s_checks.append(check_entry)
        defects.extend(group_defects)

    return {
        "p12_route_table_location": (
            f"{p12_codec_path.name}:L{p12_table_line}" if p12_table_line else "not_found"
        ),
        "phase9_wire_table_location": (
            f"{phase9_wire_path.name}:L{phase9_table_line}" if phase9_table_line else "not_found"
        ),
        "c2s_collision_checks": c2s_checks,
        "defects": list(dict.fromkeys(defects)),
    }


def run_audit(
    opcodes_csv: Path,
    opcode_registry: Path,
    p12_codec: Path,
    p12_schemas: Path,
    phase9_wire: Path,
) -> dict[str, Any]:
    entries, tbd_entries = parse_opcodes_csv(opcodes_csv)
    collisions = analyze_opcode_collisions(entries, tbd_entries=tbd_entries)
    registry = audit_opcode_registry_isolation(opcode_registry, collisions)
    wire = audit_c2s_wire_remapping(collisions, p12_codec, p12_schemas, phase9_wire)
    all_defects = list(dict.fromkeys(registry["defects"] + wire["defects"]))
    return {
        "status": "FAIL_P1" if all_defects else "PASS",
        "p1_defects": all_defects,
        "collisions": collisions,
        "opcode_registry": registry,
        "c2s_wire_verification": wire,
    }


def render_markdown_report(report: dict[str, Any], template_path: Path | None = None) -> str:
    tpl_path = template_path or (Path(__file__).resolve().parent / DEFAULT_TEMPLATE_NAME)
    template = tpl_path.read_text(encoding="utf-8")
    col = report["collisions"]
    reg = report["opcode_registry"]
    wire = report["c2s_wire_verification"]

    c2s_rows = [
        f"| `{item['canonical_opcode_hex']}` | `{item['system']}` | `{item['short_name']}` "
        f"| `{item['table']}` | `{item['wired_opcode_hex']}` | `{item['location']}` | `{item['status']}` |"
        for grp in wire["c2s_collision_checks"]
        for item in grp["entries"]
    ]
    collision_rows = [
        f"| `{grp['opcode_hex']}` | `{grp['collision_type']}` | `{', '.join(grp['affected_systems'])}` "
        f"| `{', '.join(grp['overwritten_names'])}` | `{grp['surviving_name']}` "
        f"| `{', '.join(f'L{n}' for n in grp['csv_lines'])}` |"
        for grp in col["groups"]
    ]
    verdict = (
        "P1_UNISOLATED_OPCODE_COLLISION（未按方向/域隔离，存在单表 byId.put 后写覆盖）"
        if not reg["isolated"]
        else "ISOLATED（已消费 direction 并维护分方向索引）"
    )
    return template.format(
        status=report["status"],
        p1_count=len(report["p1_defects"]),
        total_entries=col["total_entries"],
        distinct_opcodes=col["distinct_opcodes"],
        tbd_entries=col["tbd_entries"],
        total_collisions=col["total_collisions"],
        c2s_vs_c2s=col["by_type"].get("C2S_vs_C2S", 0),
        c2s_vs_s2c=col["by_type"].get("C2S_vs_S2C", 0),
        s2c_vs_s2c=col["by_type"].get("S2C_vs_S2C", 0),
        defect_codes=", ".join(report["p1_defects"]) if report["p1_defects"] else "NONE",
        registry_location=reg["source_location"],
        consumes_direction=reg["consumes_direction_field"],
        has_direction_map=reg["has_direction_isolated_map"],
        has_single_table_put=reg["has_single_table_by_id_put"],
        registry_verdict=verdict,
        p12_table_location=wire["p12_route_table_location"],
        phase9_table_location=wire["phase9_wire_table_location"],
        c2s_wire_rows="\n".join(c2s_rows) or "| - | - | - | - | - | - | - |",
        collision_rows="\n".join(collision_rows) or "| - | - | - | - | - | - |",
    )


def _build_arg_parser() -> argparse.ArgumentParser:
    default_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="L103 16-bit opcode collision & isolation auditor.")
    parser.add_argument("--repo-root", type=Path, default=default_root)
    parser.add_argument("--opcodes-csv", type=Path, default=None)
    parser.add_argument("--opcode-registry", type=Path, default=None)
    parser.add_argument("--p12-codec", type=Path, default=None)
    parser.add_argument("--p12-schemas", type=Path, default=None)
    parser.add_argument("--phase9-wire", type=Path, default=None)
    parser.add_argument("--template", type=Path, default=None)
    parser.add_argument("--json-out", type=Path, default=None)
    parser.add_argument("--markdown-out", type=Path, default=None)
    parser.add_argument("--fail-on-p1", action="store_true")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = _build_arg_parser().parse_args(argv)
    root = args.repo_root
    report = run_audit(
        opcodes_csv=args.opcodes_csv or (root / DEFAULT_OPCODES_REL),
        opcode_registry=args.opcode_registry or (root / DEFAULT_REGISTRY_REL),
        p12_codec=args.p12_codec or (root / DEFAULT_P12_CODEC_REL),
        p12_schemas=args.p12_schemas or (root / DEFAULT_P12_SCHEMAS_REL),
        phase9_wire=args.phase9_wire or (root / DEFAULT_PHASE9_WIRE_REL),
    )
    if args.json_out:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.markdown_out:
        args.markdown_out.parent.mkdir(parents=True, exist_ok=True)
        args.markdown_out.write_text(render_markdown_report(report, args.template), encoding="utf-8")
    if not args.json_out and not args.markdown_out:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    return 2 if (args.fail_on_p1 and report["p1_defects"]) else 0


if __name__ == "__main__":
    sys.exit(main())
